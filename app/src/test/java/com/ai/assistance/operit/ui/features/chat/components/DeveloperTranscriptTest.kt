package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.common.markdown.*
import com.ai.assistance.operit.ui.features.chat.components.part.DevToolField
import com.ai.assistance.operit.ui.features.chat.components.part.DevToolSheetHost
import com.ai.assistance.operit.ui.features.chat.components.part.devToolCall
import com.ai.assistance.operit.ui.features.chat.components.part.devToolParams
import com.ai.assistance.operit.ui.features.chat.components.part.devToolResultFields
import com.ai.assistance.operit.ui.features.chat.components.part.followedIn
import com.ai.assistance.operit.util.markdown.MarkdownNodeStable
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.util.stream.MutableSharedStreamImpl
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.TextStreamEvent
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.stream.withEventChannel
import java.lang.ref.WeakReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** What Orbit's developer view does with a run: written so far, still going, and finished. */
class DeveloperTranscriptTest {
    private fun xml(content: String) = MarkdownNodeStable(MarkdownProcessorType.XML_BLOCK, content, emptyList())
    private fun words(content: String) = MarkdownNodeStable(MarkdownProcessorType.PLAIN_TEXT, content, emptyList())
    private val think = xml("<think>plan</think>")
    private val tool = xml("<tool name=\"terminal\"><param name=\"command\">ls</param></tool>")

    @Test fun thinkingGoesWithTheCallRightAfterIt() {
        val pairing = toolThinking(listOf(think, words("\n"), tool, tool, words("Now this."), tool, think))
        val nodes = listOf(think, words("\n"), tool, tool, words("Now this."), tool, think)
        assertEquals(setOf(0), pairing.merged)
        assertEquals(ToolLead(listOf(think.content), listOf(0)), pairing.leadOf(2, nodes))
        // The second call lines up under the first; one after words stands by itself.
        assertEquals(ToolLead(emptyList(), emptyList()), pairing.leadOf(3, nodes))
        assertNull(pairing.leadOf(5, nodes))
    }

    @Test fun historyIsReadAtOnceWithItsRetriesAlreadyTakenBack() = runBlocking {
        val source = MutableSharedStreamImpl<String>(replay = Int.MAX_VALUE)
        val events = MutableSharedStreamImpl<TextStreamEvent>(replay = Int.MAX_VALUE)
        events.emit(TextStreamEvent(TextStreamEventType.SAVEPOINT, "retry", 4))
        events.emit(TextStreamEvent(TextStreamEventType.ROLLBACK, "retry", 7))
        listOf("keep", "bad", "good").forEach { source.emit(it) }
        source.close()
        val unread = UnreadText(source.replayCache.size)
        assertFalse(unread.caughtUp.isCompleted)
        source.withEventChannel(events).collectWithRevisions(onEvent = {
            if (it.eventType == TextStreamEventType.SAVEPOINT) unread.savepoint(it.id) else unread.rollback(it.id)
        }) { unread.append(it) }
        assertTrue(unread.caughtUp.isCompleted)
        val next = unread.take()
        assertNull(next.cutTo)
        assertEquals("keepgood", next.text)
    }

    @Test fun retryOfTextAlreadyDrawnCutsItBack() {
        val unread = UnreadText(0)
        unread.append("keep")
        unread.savepoint("retry")
        unread.append("bad")
        assertEquals("keepbad", unread.take().text)
        unread.append("worse")
        unread.rollback("retry")
        unread.append("good")
        val next = unread.take()
        assertEquals(4, next.cutTo)
        assertEquals("good", next.text)
        // The same point can be gone back to again.
        unread.rollback("retry")
        assertEquals(4, unread.take().cutTo)
    }

    private val stream = MutableSharedStreamImpl<String>(replay = Int.MAX_VALUE)
    private val writing = ChatMessage(timestamp = 20, sender = "ai", content = "", contentStream = stream)
    private val row = TranscriptRow("message:20", 0, ResponseMessageSection.ALL)
    private val nodes = listOf(think, tool, words("Next."), think, tool)
    private val items = listOf(MarkdownGroupedItem.Group(0, 1, "think-tools-0"), MarkdownGroupedItem.Single(2),
        MarkdownGroupedItem.Group(3, 4, "think-tools-3"))
    private val document = TranscriptMarkdownDocument(nodes, items, listOf(null, 0, null, null, 1), -1,
        live = true, openFrom = openFrom(nodes, items))

    private fun entry(source: Stream<String>) = TranscriptDocumentEntry("", document, WeakReference(source), 0)

    private fun rows(message: ChatMessage, entry: TranscriptDocumentEntry?, expanded: Set<String> = emptySet(),
        developer: Boolean = true, behind: Set<Long> = emptySet()) =
        transcriptMarkdownRows(listOf(row), listOf(message), listOfNotNull(entry?.let { 20L to it }).toMap(), true, true,
            { it in expanded }, {}, developer = developer, behind = behind)

    @Test fun runningPartIsOpenAndEachCallIsOneRow() {
        val rows = rows(writing, entry(stream))
        // The first group is folded: the run moved on. The last one shows its call, not its thinking apart.
        assertEquals(listOf(MarkdownGroupedItem.Group(0, 1, "think-tools-0"), MarkdownGroupedItem.Single(2),
            MarkdownGroupedItem.Group(3, 4, "think-tools-3"), MarkdownGroupedItem.Single(4)),
            rows.flatMap { listOfNotNull(it.markdownSlice!!.item) + it.markdownSlice.extraItems })
        val folded = rows(writing, entry(stream), setOf(foldedTranscriptGroupId(transcriptGroupId(20, 3))))
        assertEquals(3, folded.flatMap { listOfNotNull(it.markdownSlice!!.item) + it.markdownSlice.extraItems }.size)
    }

    @Test fun replyBeingWrittenNeverFallsBackToReadingItsStream() {
        // Nothing to draw yet, a long past still being read, and blocks that belong to another stream.
        assertNotNull(rows(writing, null).single().markdownSlice)
        assertTrue(rows(writing, null, behind = setOf(20L)).single().preparingMarkdown)
        // Blocks left from an earlier visit wait too, or the run would first show as it was then.
        assertTrue(rows(writing, entry(stream), behind = setOf(20L)).single().preparingMarkdown)
        assertEquals(emptyList<MarkdownNodeStable>(),
            rows(writing, entry(MutableSharedStreamImpl<String>())).single().markdownSlice!!.document.nodes)
        // Everywhere else it is drawn from its stream as before.
        assertEquals(listOf(row), rows(writing, entry(stream), developer = false))
    }

    @Test fun blocksStayUntilTheFinishedTextIsPrepared() {
        val finished = ChatMessage(timestamp = 20, sender = "ai", content = "short")
        assertSame(document, rows(finished, entry(stream)).first().markdownSlice!!.document)
        assertEquals(listOf(row.copy(reply = ReplyCardEnds.WHOLE)), rows(finished, null))
        // A text prepared since then, and changed again, is not shown for the new one.
        val prepared = TranscriptDocumentEntry("other", document, followedVariant = 0)
        assertTrue(rows(finished, prepared).single().preparingMarkdown)
        // Nor are the details of a call taken from the blocks of another text.
        assertNull(drawnTranscriptDocument(finished, prepared, true))
        assertNull(drawnTranscriptDocument(finished.copy(content = "other", selectedVariantIndex = 1), prepared, true))
        assertSame(document, drawnTranscriptDocument(finished.copy(content = "other"), prepared, true))
    }

    @Test fun newDocumentLeavesUnchangedRowsAlone() {
        val more = nodes.dropLast(1) + xml("<tool name=\"terminal\"><param name=\"command\">pwd</param></tool>")
        fun slice(of: TranscriptMarkdownDocument, index: Int) =
            TranscriptMarkdownSlice(of, MarkdownGroupedItem.Single(index), "message:20", false, false)
        val next = document.copy(nodes = more)
        assertEquals(slice(document, 1), slice(next, 1))
        assertNotEquals(slice(document, 4), slice(next, 4))
        // The end of the run changes how a call without a result reads.
        assertNotEquals(slice(document, 1), slice(document.copy(live = false), 1))
    }

    @Test fun argumentsReadWhileTheyAreWritten() {
        assertEquals(listOf("command" to "echo \"a\" && ls"),
            devToolParams("<tool name=\"terminal\"><param name=\"command\">echo &quot;a&quot; &amp;&amp; ls</par"))
        assertEquals(listOf("a" to "1", "b" to ""), devToolParams("<tool name=\"x\"><param name=\"a\">1</param><param name=\"b\">"))
        assertEquals(listOf("text" to "<param>1</param>", "n" to "2"),
            devToolParams("<tool name=\"x\"><param name = 'text'><![CDATA[<param>1</param>]]></param><param name=\"n\">2</param></tool>"))
        // A proxy's arguments are decoded once, not twice.
        val proxied = devToolCall("<tool name=\"package_proxy\"><param name=\"tool_name\">a:b</param>" +
            "<param name=\"params\">{&quot;text&quot;:&quot;&amp;lt;&quot;}</param></tool>", "20", 0)
        assertEquals("a:b", proxied.name)
        assertEquals(listOf("text" to "&lt;"), proxied.params)
        val call = devToolCall("<tool name=\"terminal\"><param name=\"command\">ls", "20", null)
        assertEquals("terminal", call.name)
        assertFalse(call.closed)
    }

    @Test fun openDetailsFollowTheirOwnCall() {
        fun request(content: String, index: Int?, node: Int) =
            DevToolSheetHost.Request(devToolCall(content, "20", index, node), null, true)
        // Opened while it was written, next to an earlier call of the same tool.
        val opened = request("<tool name=\"terminal\"><param name=\"command\">", null, 4).followedIn(document)
        assertEquals(4, opened.call.node)
        assertEquals(1, opened.call.index)
        assertEquals(listOf("command" to "ls"), opened.call.params)
        // The place now holds something else: the details stay, but no longer wait for more.
        val gone = request("<tool name=\"sleep\">", null, 4)
        assertEquals(gone.copy(live = false), gone.followedIn(document.copy(live = false)))
    }

    @Test fun resultIsShownByItsFieldsTheLongOnesFirst() {
        val fields = devToolResultFields(
            """{"__type":"com.x.TerminalResult","command":"ls","exitCode":0,"output":"${"line\\n".repeat(30)}"}""",
            listOf("command" to "ls"))!!
        assertEquals(listOf("output", "exitCode"), fields.map { it.name })
        assertEquals(14, fields.first().head!!.lines().size)
        assertNull(devToolResultFields("plain text", emptyList()))
        assertNull(DevToolField("", "one line").head)
    }
}

package com.ai.assistance.operit.services.core

import org.junit.Assert.*
import org.junit.Test
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageProcessMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.ai.assistance.operit.util.stream.asStream

class TranscriptWindowPolicyTest {
    @Test fun pagingPastManyHiddenStepsAdvancesWhileKeepingTheVisibleTail() {
        val structure = TranscriptStructure(emptyList())
        val tail = message(1000, "最后可见的答复")
        var page = (857L until 1000L).map { message(it).copy(sender = "ai") } + tail
        repeat(7) {
            val cursor = page.first().timestamp
            val incoming = (cursor - TRANSCRIPT_PAGE_ROWS until cursor).map { message(it).copy(sender = "ai") }
            val hidden = page.dropLast(1).associateBy { it.timestamp }
            page = mergeOrbitPage(mergeLoadedTranscriptMessages(page, incoming), structure, hidden, 1000L..1000L, older = true)
            assertEquals(cursor - TRANSCRIPT_PAGE_ROWS, page.first().timestamp)
            assertTrue(page.size <= TRANSCRIPT_WINDOW_ROWS)
            assertSame(tail, page.last())
        }
    }

    @Test fun pagingForwardFromSearchPassesHundredsOfHiddenStepsAndReachesTheNextReply() {
        val structure = TranscriptStructure(emptyList())
        val anchor = message(1L, "搜索命中")
        val answer = message(400L, "下一条可见答复")
        var page = listOf(anchor) + (2L..144L).map { message(it).copy(sender = "ai") }
        while (page.last().timestamp < answer.timestamp) {
            val cursor = page.last().timestamp
            val end = minOf(cursor + TRANSCRIPT_PAGE_ROWS, answer.timestamp)
            val incoming = (cursor + 1..end).map { if (it == answer.timestamp) answer else message(it).copy(sender = "ai") }
            val verified = page.drop(1).associateBy { it.timestamp }
            page = mergeOrbitPage(mergeLoadedTranscriptMessages(page, incoming), structure, verified, 1L..1L, older = false)
            assertSame(anchor, page.first())
            assertEquals(end, page.last().timestamp)
            assertTrue(page.size <= TRANSCRIPT_WINDOW_ROWS)
        }
        assertSame(answer, page.last())
    }

    @Test fun bothHiddenEdgesCanAdvanceAfterThreePagesButCannotRetryTheSameCursor() {
        for (direction in listOf(-1, 1)) {
            val request = direction to 300L
            assertTrue(canPrefetchTranscriptPage(request, direction to 250L, 4, setOf(300L)))
            assertFalse(canPrefetchTranscriptPage(request, request, 4, setOf(300L)))
            assertFalse(canPrefetchTranscriptPage(request, direction to 250L, 4, emptySet()))
        }
    }

    @Test fun hiddenStepUpdatedDuringPageReadStaysInWindow() {
        val confirmed = message(75)
        val updated = confirmed.copy(content = "现在可见")
        val page = listOf(message(1), updated, message(100))
        val kept = mergeOrbitPage(page, TranscriptStructure(emptyList()), mapOf(75L to confirmed), 100L..100L, older = true)
        assertSame(updated, kept[1])
        val newer = mergeOrbitPage(page, TranscriptStructure(emptyList()), mapOf(75L to confirmed), 1L..1L, older = false)
        assertSame(updated, newer[1])
    }

    @Test fun appendingALongTurnChecksOnlyIndexedEdges() = kotlinx.coroutines.runBlocking {
        var beforeChecks = 0
        var afterChecks = 0
        repeat(500) { index ->
            assertEquals(false to (index == 499), appendedTranscriptFlags(index == 0, false,
                beforeFirst = { beforeChecks++; false },
                afterLast = { afterChecks++; index == 499 }))
        }
        assertEquals(1, beforeChecks)
        assertEquals(500, afterChecks)
        assertEquals(true to false, appendedTranscriptFlags(false, true,
            beforeFirst = { error("已知的旧页边界应沿用") }, afterLast = { false }))
    }
    @Test fun statisticsForEvictedRowsNeverAppendToTheTail() {
        val rows = (80L..130L).map { message(it) }
        assertFalse(appendToReadingWindow(rows, 1L, null))
        assertFalse(appendToReadingWindow(rows, 79L, 120L..130L))
        val unsorted = rows + message(5L)
        val bounded = boundedTranscriptRows(unsorted, TranscriptStructure(emptyList()), true, false, 130L..5L)
        assertEquals(bounded.sortedBy { it.timestamp }, bounded)
    }

    @Test fun outputDoesNotGrowTheWindowWhileReadingAtTheStart() {
        val original = (1L..144L).map { message(it).copy(sender = "ai") }
        val viewport = 4L..9L
        var window = original
        for (timestamp in 145L..5000L) {
            if (appendToReadingWindow(window, timestamp, viewport)) window = window + message(timestamp)
        }
        assertSame(original, window)
        val huge = (1L..2000L).map { message(it).copy(sender = "ai") }
        val kept = boundedTranscriptRows(huge, TranscriptStructure(emptyList()), true, false, viewport)
        assertEquals(TRANSCRIPT_WINDOW_ROWS, kept.size)
        assertTrue(kept.containsAll(huge.subList(3, 9)))
    }

    @Test fun hiddenBackfillKeepsTheLiveTailAndConcurrentNewRowsAcrossMultiplePages() {
        val tail = message(1000L).copy(contentStream = emptyFlow<String>().asStream())
        val arriving = message(1001L)
        var window = (952L..999L).map { message(it) } + tail + arriving
        for (page in 0..10) {
            val first = window.first().timestamp
            val older = (first - 48 until first).map { message(it) }
            window = backfillHiddenPage(window, older, if (page == 0) tail.timestamp else arriving.timestamp)
            assertEquals(50, window.size)
            assertSame(tail, window[window.lastIndex - 1])
            assertSame(arriving, window.last())
        }
        val meta = TranscriptStructure((1L..1001L).map { metadata(it) })
        val times = window.map { it.timestamp }
        assertEquals(times, retainedTranscriptReloadTimestamps(meta, times, false, physical = true))
    }

    @Test fun completedOrCancelledVariantNeverOverridesTheStoredSelection() {
        val streams = TranscriptLiveStreams()
        val original = message(10L, "原版")
        val stream = emptyFlow<String>().asStream()
        val preview = original.copy(content = "", contentStream = stream, selectedVariantIndex = 1,
            variantCount = 2, isVariantPreview = true)
        repeat(2) {
            streams.update("chat", preview)
            val shown = streams.restore("chat", original)
            assertSame(stream, shown.contentStream)
            assertTrue(shown.isVariantPreview)
            assertEquals(1, shown.selectedVariantIndex)
            streams.finishVariant("chat", original.timestamp, stream)
            assertSame(original, streams.restore("chat", original))
        }
        streams.update("chat", original.copy(contentStream = stream))
        streams.finishVariant("chat", original.timestamp, stream)
        assertSame(stream, streams.restore("chat", original).contentStream)
    }

    @Test fun staleOrUnregisteredRegenerationCannotFinishTheActivePreview() {
        val streams = TranscriptLiveStreams()
        val stored = message(10, "已保存").copy(sender = "ai")
        val first = emptyFlow<String>().asStream()
        val second = emptyFlow<String>().asStream()
        val unregistered = emptyFlow<String>().asStream()
        val preview = stored.copy(content = "", isVariantPreview = true, contentStream = first,
            selectedVariantIndex = 1, variantCount = 2)
        streams.update("chat", preview)
        streams.finishVariant("chat", stored.timestamp, unregistered)
        assertTrue(streams.restore("chat", stored).isPreviewOf(stored.timestamp, first))

        streams.update("chat", preview.copy(contentStream = second))
        streams.update("other", preview)
        streams.finishVariant("chat", stored.timestamp, first)
        val reloaded = streams.restore("chat", stored)
        assertFalse(reloaded.isPreviewOf(stored.timestamp, first))
        assertTrue(reloaded.isPreviewOf(stored.timestamp, second))
        streams.finishVariant("chat", stored.timestamp, second)
        assertSame(stored, streams.restore("chat", stored))
        assertTrue(streams.restore("other", stored).isPreviewOf(stored.timestamp, first))
    }
    @Test fun pagingKeepsVisibleAnchorAndEvictsTheOppositeEnd() {
        val messages = (1L..200L).map { message(it) }
        val structure = TranscriptStructure(emptyList())
        val older = boundedTranscriptRows(messages, structure, false, true, 18L..24L)
        assertEquals(1L, older.first().timestamp)
        assertEquals(24L, older.last().timestamp)
        assertSame(messages[17], older[17])
        val newer = boundedTranscriptRows(messages, structure, false, false, 170L..185L)
        assertEquals(170L, newer.first().timestamp)
        assertEquals(200L, newer.last().timestamp)
    }

    @Test fun orbitPagesBoundAnEntireUninterruptedProcess() {
        val rows = (1L..499L).map { metadata(it, "ASSISTANT_INTERMEDIATE") } + metadata(500, completed = 100)
        val messages = rows.map { message(it.timestamp).copy(sender = "ai") }
        val chosen = boundedTranscriptRows(messages, TranscriptStructure(rows), true, false, 480L..490L)
        assertEquals(TRANSCRIPT_WINDOW_ROWS, chosen.size)
        assertEquals(500L, chosen.last().timestamp)
    }

    @Test fun expandedProcessCanReadBackAcrossEvictedBodies() {
        val turn = TranscriptTurn(12, 500, (1L..500L).toSet(), 0)
        val current = (1L..200L).map { message(it) } + message(500)
        val window = boundProcessBodies(current, turn, earlier = false, visible = 186L..200L)
        val present = window.mapTo(hashSetOf()) { it.timestamp }
        assertEquals(57L, window.first().timestamp)
        assertEquals(500L, window.last().timestamp)
        assertEquals((25L..56L).toList(), processPage(turn, present, earlier = true))
        assertEquals((201L..232L).toList(), processPage(turn, present, earlier = false))
    }

    @Test fun developerViewShowsTheFinalAcrossPhysicalPagesOfOneLongReply() {
        val metadata = (1L..239L).map { metadata(it, "ASSISTANT_INTERMEDIATE") } + metadata(240, completed = 100)
        val structure = TranscriptStructure(metadata)
        val turn = structure.turns.single()
        val rows = metadata.map { message(it.timestamp).copy(sender = "ai") }
        val middlePage = rows.subList(96, 144)
        val middle = middlePage.mapTo(hashSetOf()) { it.timestamp }

        assertEquals(listOf(240L), missingProcessFinals(structure, middle))
        assertEquals((65L..96L).toList(), processPage(turn, middle, earlier = true))
        assertEquals((145L..176L).toList(), processPage(turn, middle, earlier = false))
        val older = boundedTranscriptRows(rows.take(144), structure, true, true, 97L..100L)
        val newer = boundedTranscriptRows(rows.drop(96), structure, true, false, 140L..144L)
        assertTrue(older.containsAll(middlePage.take(4)))
        assertTrue(newer.containsAll(middlePage.takeLast(5)))
        assertEquals(listOf(240L), missingProcessFinals(structure, older.mapTo(hashSetOf()) { it.timestamp }))
        assertTrue(missingProcessFinals(structure, newer.mapTo(hashSetOf()) { it.timestamp }).isEmpty())
    }

    private fun message(timestamp: Long, content: String = "") =
        ChatMessage(timestamp = timestamp, sender = "user", content = content)
    private fun metadata(timestamp: Long, mode: String = "NORMAL", completed: Long = 0) =
        ChatMessageProcessMetadata(timestamp, "ai", mode, 10, completed, 0, 0)

    @Test fun olderPagesNeverUnloadTheAlreadyLoadedNewerMessages() {
        val latest = (400L..499L).map { message(it) }
        val older = mergeLoadedTranscriptMessages(latest, (200L..399L).map { message(it) })
        val oldest = mergeLoadedTranscriptMessages(older, (0L..199L).map { message(it) })
        assertEquals((0L..499L).toList(), oldest.map { it.timestamp })
        assertSame(latest.last(), oldest.last())
    }

    @Test fun newerPagesAlsoKeepOldHistoryAndDoNotOverwriteConcurrentUpdates() {
        val current = (0L..399L).map { message(it, "current") }
        val merged = mergeLoadedTranscriptMessages(current, (390L..499L).map { message(it, "fetched") })
        assertEquals(500, merged.size)
        assertSame(current[399], merged[399])
        assertEquals("fetched", merged.last().content)
    }

    @Test fun reloadKeepsLoadedRowsAndAddsAtMostOneAdjacentPage() {
        val structure = TranscriptStructure((0L..600L).map { metadata(it) })
        assertEquals((100L..548L).toList(),
            retainedTranscriptReloadTimestamps(structure, (100L..500L).toList(), false))
        assertEquals((100L..500L).toList(),
            retainedTranscriptReloadTimestamps(structure, (100L..500L).toList(), true))
    }

    @Test fun reloadRetainsOpenedProcessButDoesNotLoadUnopenedOrDeletedBodies() {
        val structure = TranscriptStructure(listOf(
            metadata(1, "ASSISTANT_INTERMEDIATE"),
            metadata(3, "ASSISTANT_INTERMEDIATE"),
            metadata(4, completed = 100),
            metadata(5),
        ))
        assertEquals(listOf(1L, 4L, 5L),
            retainedTranscriptReloadTimestamps(structure, listOf(1L, 2L, 4L), false))
        assertEquals(listOf(4L, 5L),
            retainedTranscriptReloadTimestamps(structure, listOf(4L), false))
    }

    @Test fun staleFailureCannotClearNewLoadingState() {
        val controller = CurrentChatWindowController()
        val old = controller.generation()
        assertTrue(controller.beginLoadingDisplayWindow())
        controller.reset()
        assertTrue(controller.beginLoadingDisplayWindow())
        controller.finishLoadingDisplayWindowFailure(old)
        assertTrue(controller.isLoadingDisplayWindow.value)
        assertFalse(controller.isCurrent(old))
    }

    @Test fun commitOutsideThePageGateLeavesAPageLoadRunning() {
        val controller = CurrentChatWindowController()
        val flow = MutableStateFlow(listOf(message(10)))
        assertTrue(controller.beginLoadingDisplayWindow())
        assertTrue(controller.tryApplyLoadResult(CurrentChatWindowLoadResult(listOf(message(5), message(10)), false, false),
            flow, controller.generation(), flow.value, endsLoad = false))
        assertTrue(controller.isLoadingDisplayWindow.value)
        assertFalse(controller.beginLoadingDisplayWindow())
        controller.applyLoadResult(CurrentChatWindowLoadResult(flow.value, false, false), flow)
        assertFalse(controller.isLoadingDisplayWindow.value)
    }

    @Test fun initialFailureRetriesOnlyItsOwnSelectionAndOnlyOnce() {
        val window = CurrentChatWindowController()
        val attempt = window.beginInitialLoad()
        window.failInitialLoad("A", attempt)
        val failure = requireNotNull(window.initialLoadFailure.value)
        assertFalse(failure.matchesSelection("B", null))
        assertFalse(failure.matchesSelection("A", null, expected = "embedded-B"))
        assertTrue(failure.matchesSelection("A", null, expected = "A"))
        assertFalse(window.takeInitialRetry(failure, "A", "B"))
        assertEquals(failure, window.initialLoadFailure.value)
        assertTrue(window.takeInitialRetry(failure, "A", null))
        assertNull(window.initialLoadFailure.value)
        assertFalse(window.takeInitialRetry(failure, "A", null))
    }

    @Test fun returningToTheSameChatRejectsLateErrorsAndOldRetryButtons() {
        val window = CurrentChatWindowController()
        val old = window.beginInitialLoad()
        window.failInitialLoad("A", old)
        val oldButton = requireNotNull(window.initialLoadFailure.value)
        val other = window.beginInitialLoad()
        val current = window.beginInitialLoad()
        window.failInitialLoad("A", old)
        window.failInitialLoad("B", other)
        assertNull(window.initialLoadFailure.value)
        window.failInitialLoad("A", current)
        assertFalse(window.takeInitialRetry(oldButton, "A", null))
        val currentButton = requireNotNull(window.initialLoadFailure.value)
        assertTrue(window.takeInitialRetry(currentButton, "A", "A"))
        val retry = window.beginInitialLoad()
        val rows = MutableStateFlow(listOf(message(1)))
        val loaded = listOf(message(2))
        assertTrue(window.tryApplyLoadResult(CurrentChatWindowLoadResult(loaded, false, false), rows, retry))
        assertFalse(window.tryApplyLoadResult(CurrentChatWindowLoadResult(emptyList(), false, false), rows, old))
        assertEquals(loaded, rows.value)
        assertNull(window.initialLoadFailure.value)
    }

    @Test fun refreshCannotDiscardAPageLoadedDuringItsDatabaseRead() {
        val controller = CurrentChatWindowController()
        val flow = MutableStateFlow(listOf(message(10)))
        val expected = flow.value
        val generation = controller.generation()
        val page = mergeLoadedTranscriptMessages(flow.value, listOf(message(1)))
        controller.applyLoadResult(CurrentChatWindowLoadResult(page, true, false), flow)
        assertFalse(controller.tryApplyLoadResult(
            CurrentChatWindowLoadResult(expected, true, false), flow, generation, expected))
        assertEquals(listOf(1L, 10L), flow.value.map { it.timestamp })
        val retrySnapshot = flow.value
        assertTrue(controller.tryApplyLoadResult(
            CurrentChatWindowLoadResult(listOf(message(1, "edited"), message(10)), true, false),
            flow, generation, retrySnapshot))
        assertEquals("edited", flow.value.first().content)
        controller.reset()
        assertFalse(controller.tryApplyLoadResult(
            CurrentChatWindowLoadResult(expected, false, false), flow, generation))
    }

    @Test
    fun developerWindowRefillsStandaloneRowsOrbitDropped() {
        fun row(t: Long, sender: String, mode: String = "NORMAL", sentAt: Long = 0, completed: Long = 0) =
            ChatMessageProcessMetadata(t, sender, mode, sentAt, completed, 0, 0)
        // 1 user, 2 hidden wake-up, 3 step + 4 final of one reply, 5 hidden wake-up, 6 user.
        val structure = TranscriptStructure(listOf(
            row(1, "user"), row(2, "user", "HIDDEN_PLACEHOLDER"),
            row(3, "ai", "ASSISTANT_INTERMEDIATE", sentAt = 3), row(4, "ai", sentAt = 3, completed = 4),
            row(5, "user", "HIDDEN_PLACEHOLDER"), row(6, "user"),
        ))
        // The step inside the reply loads with its process; only standalone rows come back.
        assertEquals(listOf(1L, 2L, 4L, 5L, 6L), developerWindowTimestamps(structure, listOf(1L, 4L, 6L), null))
        assertNull(developerWindowTimestamps(structure, listOf(1L, 2L, 4L, 5L, 6L), null))
        assertNull(developerWindowTimestamps(structure, emptyList(), null))

        // A long hole is cut to one window around what is on screen.
        val many = TranscriptStructure((1L..400L).map { row(it, "user", if (it % 2 == 0L) "HIDDEN_PLACEHOLDER" else "NORMAL") })
        val loaded = (1L..400L).filter { it % 2 == 1L }
        val around = developerWindowTimestamps(many, loaded, 200L..203L)!!
        assertEquals(TRANSCRIPT_WINDOW_ROWS, around.size)
        assertTrue(200L in around && 203L in around)
        assertEquals(around.sorted(), around)
        // Without a place on screen: the newest of the window (it ends at its last loaded row).
        assertEquals(399L, developerWindowTimestamps(many, loaded, null)!!.last())
        // Two rows Orbit showed together keep everything between them, however many hidden rows that is.
        val both = developerWindowTimestamps(many, loaded, 101L..399L)!!
        assertEquals(101L, both.first())
        assertEquals(399L, both.last())
    }
}

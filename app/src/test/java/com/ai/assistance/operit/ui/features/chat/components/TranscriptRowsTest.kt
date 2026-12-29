package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import org.junit.Assert.*
import org.junit.Test

class TranscriptRowsTest {
    @Test fun activeTurnKeepsEventsInOneCardBeforeACollapseGroupExists() {
        val messages = listOf(
            ChatMessage(timestamp = 1, sender = "user", content = "start", sentAt = 100),
            ChatMessage(timestamp = 2, sender = "ai", content = "working", sentAt = 100,
                displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE),
            ChatMessage(timestamp = 3, sender = "user", content = "update",
                displayMode = ChatMessageDisplayMode.COLLABORATION_EVENT),
            ChatMessage(timestamp = 4, sender = "ai", content = "continue", sentAt = 100),
        )
        val rows = withCardEnds(transcriptRows(messages, ResponseProcessState(emptyMap(), { true }, {}, {})))
        assertEquals(listOf(true, true, false, false), rows.map { it.cardFirst })
        assertEquals(listOf(true, false, false, true), rows.map { it.cardLast })
    }

    @Test fun slicesOfAnUngroupedMessageShareOneCard() {
        val rows = withCardEnds(listOf(
            TranscriptRow("first", 0, ResponseMessageSection.ALL),
            TranscriptRow("second", 0, ResponseMessageSection.ALL),
            TranscriptRow("other", 1, ResponseMessageSection.ALL),
        ))
        assertEquals(listOf(true, false, true), rows.map { it.cardFirst })
        assertEquals(listOf(false, true, true), rows.map { it.cardLast })
    }

    @Test fun aReplyWrittenAsSeveralMessagesClosesItsCardOnce() {
        // Old versions could write one reply as several messages that share a sentAt and repeat the turn's
        // totals, so only the last of them may close the card the statistics hang off.
        val messages =
            listOf(
                message(1, "user"),
                message(2, "ai").copy(sentAt = 100),
                message(3, "ai").copy(sentAt = 100),
                message(4, "ai").copy(sentAt = 100),
            )

        val rows = withCardEnds(transcriptRows(messages, ResponseProcessState(emptyMap(), { true }, {}, {})))
        val reply = rows.drop(1)

        assertEquals(listOf(true, false, false), reply.map { it.cardFirst })
        assertEquals(listOf(false, false, true), reply.map { it.cardLast })
    }

    @Test fun aReplySplitByMessageBreaksShowsTheFirstPartsTotalsOnTheCardsLastPart() {
        fun part(timestamp: Long, input: Int, output: Int) = ChatMessage(
            timestamp = timestamp, sender = "ai", content = "part", sentAt = 100, completedAt = 200,
            inputTokens = input, outputTokens = output,
        )
        val split = listOf(message(1, "user"), part(2, 50, 7), part(3, 0, 0), part(4, 0, 0))
        val rows = withCardEnds(transcriptRows(split, ResponseProcessState(emptyMap(), { true }, {}, {})))
        assertEquals(mapOf(3 to 1), splitReplyStatsSources(rows, split))

        // Parts that each carry the totals need no borrowing.
        val repeated = listOf(message(1, "user"), part(2, 50, 7), part(3, 50, 7))
        val repeatedRows = withCardEnds(transcriptRows(repeated, ResponseProcessState(emptyMap(), { true }, {}, {})))
        assertTrue(splitReplyStatsSources(repeatedRows, repeated).isEmpty())
    }

    @Test fun theDeveloperViewDrawsAWholeReplyAsOneCard() {
        fun reply(timestamp: Long, mode: ChatMessageDisplayMode = ChatMessageDisplayMode.NORMAL, turn: Long = 100) = ChatMessage(
            timestamp = timestamp, sender = "ai", content = "part", sentAt = turn, completedAt = 200, displayMode = mode)
        fun mail(timestamp: Long) = message(timestamp, "user").copy(displayMode = ChatMessageDisplayMode.COLLABORATION_EVENT)
        val step = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE
        fun ends(vararg messages: ChatMessage) = replyCardEnds(
            transcriptRows(messages.toList(), ResponseProcessState(emptyMap(), { true }, {}, {})), messages.toList()).toList()

        // Mail that comes in the middle is inside; mail the reply answers stands before it.
        assertEquals(listOf(null, ReplyCardEnds.TOP, ReplyCardEnds.MIDDLE, ReplyCardEnds.BOTTOM),
            ends(message(1, "user"), reply(2, step), mail(3), reply(4)))
        assertEquals(listOf(null, ReplyCardEnds.WHOLE), ends(mail(1), reply(2)))
        // The user cutting in ends the card, and the rest of the turn starts another.
        assertEquals(listOf(ReplyCardEnds.WHOLE, null, ReplyCardEnds.WHOLE),
            ends(reply(1, step), message(2, "user"), reply(3)))
        // Two replies in a row are two cards.
        assertEquals(listOf(ReplyCardEnds.WHOLE, ReplyCardEnds.WHOLE), ends(reply(1), reply(2, turn = 101)))
    }

    @Test fun aReplysCardGoesOnPastRowsThatDrawNothing() {
        fun part(timestamp: Long, turn: Long) =
            ChatMessage(timestamp = timestamp, sender = "ai", content = "part", sentAt = turn, completedAt = 200)
        val messages = listOf(part(1, 90), part(2, 100), part(3, 100))
        val body = ResponseMessageSection.BODY
        // The second part of the folded reply has a key of its own; the page link before the fold is not the first reply's end.
        assertEquals(
            listOf(ReplyCardEnds.WHOLE, null, ReplyCardEnds.TOP, null, ReplyCardEnds.MIDDLE, ReplyCardEnds.BOTTOM),
            replyCardEnds(listOf(
                TranscriptRow("before", 0, ResponseMessageSection.ALL, cardKey = "turn:90"),
                TranscriptRow("earlier", -1, body, loadMore = true, cardKey = "group:1"),
                TranscriptRow("head", 1, ResponseMessageSection.HEADER, cardKey = "group:1"),
                TranscriptRow("more", -1, body, loadMore = true, cardKey = "group:1"),
                TranscriptRow("first", 1, body, cardKey = "group:1"),
                TranscriptRow("second", 2, ResponseMessageSection.ALL, cardKey = "turn:100"),
            ), messages).toList(),
        )
        // The bar of a fold whose reply is not loaded is no part of the reply above it.
        assertEquals(listOf(ReplyCardEnds.WHOLE, ReplyCardEnds.WHOLE), replyCardEnds(listOf(
            TranscriptRow("before", 0, ResponseMessageSection.ALL, cardKey = "turn:90"),
            TranscriptRow("head", -1, ResponseMessageSection.HEADER, cardKey = "group:1"),
        ), messages).toList())
    }

    @Test fun selectionKeepsIdentityWhenProcessRowsAreInserted() {
        val selected = TranscriptSelection()
        fun message(timestamp: Long) = ChatMessage(timestamp = timestamp, sender = "ai", content = "")
        var before by selected.forMessages(listOf(message(20)))
        before = setOf(0)
        var after by selected.forMessages(listOf(message(10), message(11), message(20)))
        assertEquals(setOf(2), after)
        assertEquals(setOf(20L), selected.timestamps)
        after = emptySet()
        assertTrue(before.isEmpty())
    }

    @Test fun finalOnlyWindowStillHasSummaryAndFinalBody() {
        val group = ResponseProcessGroup(10, 0, 0, 50, 0)
        val state = ResponseProcessState(mapOf(0 to group), { false }, {}, {})
        val rows = transcriptRows(listOf(ChatMessage(timestamp = 20, sender = "ai", content = "final")), state)
        assertEquals(listOf("process:10", "message:20"), rows.map { it.key })
        assertEquals(ResponseMessageSection.BODY, rows.last().section)
    }

    @Test fun expansionKeepsSummaryKeyAndPagesBeforeFinal() {
        val messages = listOf(11L, 20L).map { ChatMessage(timestamp = it, sender = "ai", content = "") }
        val group = ResponseProcessGroup(10, 0, 1, 50)
        val state = ResponseProcessState(
            mapOf(0 to group, 1 to group), { true }, {}, {}, { true },
        )
        assertEquals(
            listOf("process:10", "message:11", "more:10", "message:20"),
            transcriptRows(messages, state).map { it.key },
        )
    }

    @Test fun cardsOfATurnStayWhereTheyHappenedInsideTheTurnsCard() {
        val messages =
            listOf(
                message(1, "user"),
                message(11, "ai", ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE),
                message(12, "user", ChatMessageDisplayMode.COLLABORATION_EVENT),
                message(13, "ai", ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE),
                message(14, "user", ChatMessageDisplayMode.COLLABORATION_EVENT),
                message(15, "ai"),
            )
        val group = ResponseProcessGroup(100, 1, 5, 50, 1)
        val state = ResponseProcessState((1..5).associateWith { group }, { true }, {}, {})

        val rows = withCardEnds(transcriptRows(messages, state))

        // A card is a step of the turn, so it keeps its place in the sequence of that turn.
        assertEquals(
            listOf("message:1", "process:100", "message:11", "message:12", "message:13", "message:14", "message:15"),
            rows.map { it.key },
        )
        // The whole turn still renders as one card: only its first and last rows round it off, and
        // everything between them - process, cards, the answer - sits inside that same card.
        val turn = rows.filter { it.group != null && it.section != ResponseMessageSection.HEADER }
        assertEquals(
            listOf("message:11"),
            turn.filter { it.cardFirst }.map { it.key },
        )
        assertEquals(
            listOf("message:15"),
            turn.filter { it.cardLast }.map { it.key },
        )
        // The summary row renders the identity, not the card.
        val summary = rows.single { it.key == "process:100" }
        assertTrue(summary.cardFirst && summary.cardLast)
    }

    @Test fun aFoldedProcessKeepsItsProcessAndCardsHidden() {
        val messages =
            listOf(
                message(1, "user"),
                message(11, "ai", ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE),
                message(12, "user", ChatMessageDisplayMode.COLLABORATION_EVENT),
                message(13, "ai"),
                message(14, "user", ChatMessageDisplayMode.COLLABORATION_EVENT),
            )
        val group = ResponseProcessGroup(100, 1, 3, 50, 1)
        val state =
            ResponseProcessState(
                mapOf(1 to group, 2 to group, 3 to group),
                { false }, {}, {},
            )

        val rows = transcriptRows(messages, state)

        // Nothing of the folded process shows, and the card with no reply yet keeps its own row.
        assertEquals(listOf("message:1", "process:100", "message:13", "message:14"), rows.map { it.key })
    }

    @Test fun aMessageOutsideAnyTurnIsAWholeCardOfItsOwn() {
        val messages =
            listOf(
                message(1, "user"),
                message(2, "ai"),
                message(3, "user", ChatMessageDisplayMode.COLLABORATION_EVENT),
            )

        val rows = withCardEnds(transcriptRows(messages, ResponseProcessState(emptyMap(), { true }, {}, {})))

        assertEquals(listOf("message:1", "message:2", "message:3"), rows.map { it.key })
        assertTrue(rows.all { it.cardFirst && it.cardLast })
    }

    private fun message(
        timestamp: Long,
        sender: String,
        displayMode: ChatMessageDisplayMode = ChatMessageDisplayMode.NORMAL,
    ) =
        ChatMessage(
            sender = sender,
            content = "message $timestamp",
            timestamp = timestamp,
            displayMode = displayMode,
        )
}

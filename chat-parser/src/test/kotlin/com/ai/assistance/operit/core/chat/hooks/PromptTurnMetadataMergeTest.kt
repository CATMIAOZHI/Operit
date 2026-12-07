package com.ai.assistance.operit.core.chat.hooks

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptTurnMetadataMergeTest {

    @Test fun mergeAdjacentTurns_keepsPreviousMetadataWhenCurrentEmpty() {
        val turns = listOf(
            PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf("x" to 1)),
            PromptTurn(PromptTurnKind.USER, "b")
        )
        assertEquals(mapOf("x" to 1), turns.mergeAdjacentTurns().single().metadata)
    }

    @Test fun mergeAdjacentTurns_mergesMetadataMaps() {
        val turns = listOf(
            PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf("x" to 1)),
            PromptTurn(PromptTurnKind.USER, "b", metadata = mapOf("y" to 2))
        )
        assertEquals(mapOf("x" to 1, "y" to 2), turns.mergeAdjacentTurns().single().metadata)
    }

    @Test fun mergeAdjacentTurns_joinsSourceRows() {
        val turns = listOf(
            PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf(PROMPT_SOURCE_ROWS to "10")),
            PromptTurn(PromptTurnKind.USER, "b", metadata = mapOf(PROMPT_SOURCE_ROWS to "20"))
        )
        assertEquals(listOf(10L, 20L), turns.mergeAdjacentTurns().single().sourceRows())
    }

    @Test fun mergeAdjacentTurns_sourceUnknownWhenOnlyOneSideHasRows() {
        val turns = listOf(
            PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf(PROMPT_SOURCE_ROWS to "10")),
            PromptTurn(PromptTurnKind.USER, "added by a hook")
        )
        assertEquals(null, turns.mergeAdjacentTurns().single().sourceRows())
    }

    @Test fun sourceRows_unknownWhenAnyPartCannotBeRead() {
        assertEquals(null, PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf(PROMPT_SOURCE_ROWS to "10,invalid")).sourceRows())
        assertEquals(listOf(10L, 20L), PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf(PROMPT_SOURCE_ROWS to "10, 20")).sourceRows())
    }

    @Test fun keepingSourcesOf_dropsTheSourceOfARewrittenTurn() {
        val given = listOf(
            PromptTurn(PromptTurnKind.USER, "a", metadata = mapOf(PROMPT_SOURCE_ROWS to "10")),
            PromptTurn(PromptTurnKind.ASSISTANT, "b", metadata = mapOf(PROMPT_SOURCE_ROWS to "20")),
        )
        val back = listOf(
            given[0].copy(metadata = given[0].metadata + ("x" to 1)),
            given[1].copy(content = "b and what the hook added"),
        ).keepingSourcesOf(given)
        assertEquals(listOf(10L), back[0].sourceRows())
        assertEquals(null, back[1].sourceRows())
        assertEquals("b and what the hook added", back[1].content)
    }

    @Test fun sameWithoutPromptSource_leavesOnlyTheSourceOut() {
        val withSource = mapOf(PROMPT_SOURCE_ROWS to "10", "x" to 1)
        assertEquals(true, withSource.sameWithoutPromptSource(mapOf("x" to 1)))
        assertEquals(false, withSource.sameWithoutPromptSource(mapOf("x" to 2)))
        assertEquals(false, withSource.sameWithoutPromptSource(mapOf("y" to null)))
        assertEquals(true, mapOf<String, Any?>(PROMPT_SOURCE_ROWS to "10").sameWithoutPromptSource(emptyMap()))
        assertEquals(mapOf("x" to 1), withSource.withoutPromptSource())
    }
}

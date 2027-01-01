package com.ai.assistance.operit.api.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.sameWithoutPromptSource
import com.ai.assistance.operit.core.chat.hooks.withoutPromptSource
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.ContentFingerprint

/**
 * Only an unchanged request prefix can reuse the server's input count. Each provider keeps its
 * last tracker for the life of the process, so the history is kept as fingerprints, not text.
 * [estimate] is the app's own count of the whole request.
 */
internal class RequestInputUsage(
    history: List<PromptTurn>,
    private val tools: List<ToolPrompt>?,
    val estimate: Int? = null,
) {
    companion object {
        /**
         * What to multiply an estimate by to get what the server counts: [actual] tokens for a request
         * estimated at [estimate]. Null when one is unknown, or when they are too far apart to be counts
         * of the same request (a server that leaves out its cached part, say).
         */
        fun scale(actual: Long?, estimate: Int?): Double? {
            if (actual == null || actual <= 0 || estimate == null || estimate <= 0) return null
            return (actual.toDouble() / estimate).takeIf { it in 0.3..3.0 }
        }
    }

    private data class TurnKey(
        val kind: Any,
        val toolName: String?,
        val metadata: Map<String, Any?>,
        val content: ContentFingerprint,
    )

    private val history: List<TurnKey> = history.map(::keyOf)
    private var attempt = 0
    private var input: Long? = null

    @Synchronized
    fun actualInput(): Long? = input

    @Synchronized
    fun scale(): Double? = scale(input, estimate)

    @Synchronized
    fun report(usage: ProviderUsageSnapshot, attemptNumber: Int) {
        if (attemptNumber < attempt) return
        if (attemptNumber != attempt || usage.completeSnapshot) input = null
        attempt = attemptNumber
        usage.totalInputTokens?.takeIf { it >= 0 }?.let { input = it }
    }

    @Synchronized
    fun baseline(nextHistory: List<PromptTurn>, nextTools: List<ToolPrompt>?): Pair<Long, Int>? {
        val actual = input ?: return null
        if (tools != nextTools || nextHistory.size < history.size) return null
        // Turn by turn, stopping at the first that differs; cheap fields before the text.
        for (index in history.indices) {
            val kept = history[index]
            val next = nextHistory[index]
            if (next.kind != kept.kind || next.toolName != kept.toolName || next.content.length != kept.content.length ||
                !next.metadata.sameWithoutPromptSource(kept.metadata) || ContentFingerprint.of(next.content) != kept.content) return null
        }
        return actual to history.size
    }

    // Where a turn came from is not part of what the server counted.
    private fun keyOf(turn: PromptTurn) =
        TurnKey(turn.kind, turn.toolName, turn.metadata.withoutPromptSource(), ContentFingerprint.of(turn.content))
}

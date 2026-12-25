package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.core.agent.collaboration.CollaborationCheckpoint
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.chat.hooks.withContent
import com.ai.assistance.operit.util.ChatUtils
import kotlin.coroutines.cancellation.CancellationException

/**
 * The checkpoint a subagent or a background reading run goes on from after its context filled up.
 * Its history is quoted as text in one request, so that request must fit the summary model by itself.
 */
internal object CheckpointSummary {
    /** Tokens the "characters omitted" mark of a clipped turn takes. */
    private const val CLIP_MARK_TOKENS = 20L
    /** Less room than this for a clipped turn leaves it out: so short a part says nothing useful. */
    private const val MIN_CLIP_TOKENS = 200L
    /** The newest clipped turn always gets at least 1/this of a summary request's budget. */
    private const val CLIP_MIN_SHARE_DIVISOR = 5L
    /** The last, smallest summary request, in tokens: fits a small summary model. */
    private const val SMALL_SUMMARY_MODEL_BUDGET = 5_000

    /**
     * Has [summarize] write the checkpoint of [history], thinking included, quoting at most about
     * [budget] tokens of it. The summary model may read less than that: each "too long" rejection sends
     * less, the way the chat's own summary does, and the last try is small enough for a summary model
     * with a far smaller window than this chat's, still with an excerpt of the latest progress.
     */
    suspend fun write(
        history: List<PromptTurn>,
        budget: Int,
        summarize: suspend (List<PromptTurn>) -> String,
    ): String {
        val talk = Talk(readable(history))
        val first = talk.tokens.coerceAtMost(budget.toLong()).toInt()
        // Worked out only as far as needed: most requests fit at once.
        val budgets = sequence {
            yield(first)
            val shorter = ContextCompaction.shrinkTargets(first.toLong(), minOf(first.toLong(), talk.bareTokens))
            yieldAll(shorter)
            yield(minOf(shorter.lastOrNull() ?: first, SMALL_SUMMARY_MODEL_BUDGET))
        }
        var lastSent: List<PromptTurn>? = null
        var lastOverflow: Exception? = null
        for ((step, target) in budgets.withIndex()) {
            val input = shorten(talk, target, afterOverflow = step > 0)
            // Cut no shorter at this step (earlier checkpoints alone fill it): sending it again would
            // only be rejected again.
            if (input == lastSent) continue
            lastSent = input
            try {
                return summarize(CollaborationCheckpoint.summaryInput(input))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!ContextCompaction.isContextOverflow(e)) throw e
                lastOverflow = e
            }
        }
        throw checkNotNull(lastOverflow)
    }

    /** The turns a summary reads; sizes are counted once, as a turn can hold megabytes and every try needs them. */
    private class Talk(val turns: List<PromptTurn>) {
        val sizes = sizesOf(turns)
        val tokens = sizes.sumOf { it.toLong() }
        /** The same turns with the replies' own thinking left out; one that was only thinking is blank. */
        val bare by lazy {
            turns.map { if (it.kind == PromptTurnKind.ASSISTANT) it.withContent(ContextCompaction.withoutThinking(it.content)) else it }
        }
        val bareSizes by lazy { sizesOf(bare) }
        val bareTokens by lazy { bareSizes.sumOf { it.toLong() } }

        private fun sizesOf(turns: List<PromptTurn>) =
            IntArray(turns.size) { ContextCompaction.estimateTokens(turns[it].content) }
    }

    /** What the summary reads of [history]: no system prompts, and replies without the providers' own data. */
    private fun readable(history: List<PromptTurn>): List<PromptTurn> = history.mapNotNull { turn ->
        when (turn.kind) {
            PromptTurnKind.SYSTEM -> null
            PromptTurnKind.ASSISTANT -> turn.withContent(
                ChatUtils.stripOpenAiResponsesReasoningMeta(ChatUtils.stripGeminiThoughtSignatureMeta(turn.content))
            ).takeIf { it.content.isNotBlank() }
            else -> turn
        }
    }

    /**
     * [talk] cut to about [budget] tokens. In a long run the thinking can outgrow everything else
     * together, so the oldest replies lose theirs first; only then are the oldest turns left out.
     */
    private fun shorten(talk: Talk, budget: Int, afterOverflow: Boolean): List<PromptTurn> {
        if (budget <= 0 || talk.tokens <= budget) return talk.turns
        var total = talk.tokens
        // The turns before this one go in without their thinking.
        var bareUntil = 0
        while (bareUntil < talk.turns.size && total > budget) {
            total -= talk.sizes[bareUntil] - talk.bareSizes[bareUntil]
            bareUntil++
        }
        val kept = talk.turns.indices.filter { it >= bareUntil || talk.bare[it].content.isNotBlank() }
        return fit(
            kept.map { if (it < bareUntil) talk.bare[it] else talk.turns[it] },
            IntArray(kept.size) { kept[it].let { index -> if (index < bareUntil) talk.bareSizes[index] else talk.sizes[index] } },
            budget, afterOverflow,
        )
    }

    /**
     * [talk], whose turns take [sizes] tokens, cut to about [budget] tokens: earlier checkpoints stay,
     * then the newest turns.
     */
    private fun fit(talk: List<PromptTurn>, sizes: IntArray, budget: Int, afterOverflow: Boolean): List<PromptTurn> {
        if (budget <= 0 || sizes.sumOf { it.toLong() } <= budget) return talk
        fun isSummary(index: Int) = talk[index].kind == PromptTurnKind.SUMMARY
        val summaryTokens = talk.indices.sumOf { if (isSummary(it)) sizes[it].toLong() else 0L }
        var left = budget.toLong() - summaryTokens
        // The turns from here on are kept whole.
        var keptFrom = talk.size
        var clippedAt = -1
        var clippedRoom = 0L
        // Room the newest turn takes from the checkpoints when they leave it too little.
        var reserved = 0L
        for (index in talk.indices.reversed()) {
            if (isSummary(index)) continue
            if (sizes[index] > left) {
                // The newest turn alone is over the budget (one huge tool result): its start and end
                // go in, so the summary does not miss the latest progress. When the checkpoints leave
                // it less than a small share of the budget, it takes that share from them: all of it
                // stays within the budget, which shrinks on each retry.
                if (keptFrom == talk.size) {
                    val share = budget / CLIP_MIN_SHARE_DIVISOR
                    val room = maxOf(left, share) - CLIP_MARK_TOKENS
                    if (room >= MIN_CLIP_TOKENS) {
                        clippedAt = index
                        clippedRoom = room
                        if (left < share) reserved = share
                    }
                }
                break
            }
            left -= sizes[index]
            keptFrom = index
        }
        // Checkpoints over what the budget leaves them are cut down alike, each keeping its start and end.
        val summaryRoom = budget.toLong() - reserved
        // Only once a request was rejected as too long: the budget is this app's own until then.
        val shrinkSummaries = afterOverflow && summaryTokens > summaryRoom && summaryTokens > 0
        return talk.mapIndexedNotNull { index, turn ->
            when {
                isSummary(index) ->
                    if (shrinkSummaries) clip(turn, sizes[index] * summaryRoom / summaryTokens - CLIP_MARK_TOKENS) else turn
                index >= keptFrom -> turn
                index == clippedAt -> clip(turn, clippedRoom)
                else -> null
            }
        }
    }

    /** [turn] cut to about [tokens], keeping its start and its end. */
    private fun clip(turn: PromptTurn, tokens: Long): PromptTurn {
        // Wide characters count 0.6 tokens each, so this many characters stay within [tokens].
        val chars = (tokens * 5 / 3).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val text = turn.content
        if (text.length <= chars) return turn
        val head = chars * 2 / 3
        val tail = chars - head
        val omitted = text.length - head - tail
        return turn.copy(
            content = text.take(head) + "\n[... " + omitted + " characters omitted ...]\n" + text.takeLast(tail),
        )
    }
}

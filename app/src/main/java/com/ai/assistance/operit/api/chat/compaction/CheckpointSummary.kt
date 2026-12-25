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
     * Has [summarize] write the checkpoint of [history], quoting at most about [budget] tokens of it.
     * The summary model may read less than that: each "too long" rejection sends a smaller share, the
     * way the chat's own summary does, and the last try is small enough for a summary model with a far
     * smaller window than this chat's, still with an excerpt of the latest progress.
     */
    suspend fun write(
        history: List<PromptTurn>,
        budget: Int,
        summarize: suspend (List<PromptTurn>) -> String,
    ): String {
        val talk = readable(history)
        // Counted once: a turn can hold megabytes, and every try needs the sizes.
        val sizes = IntArray(talk.size) { ContextCompaction.estimateTokens(talk[it].content) }
        val first = sizes.sumOf { it.toLong() }.coerceAtMost(budget.toLong()).toInt()
        val shares = ContextCompaction.SHRINK_STEPS.map { (first * it).toInt() }
        val budgets = listOf(first) + shares + minOf(shares.last(), SMALL_SUMMARY_MODEL_BUDGET)
        var lastSent: List<PromptTurn>? = null
        var lastOverflow: Exception? = null
        for ((step, target) in budgets.withIndex()) {
            val input = fit(talk, sizes, target, afterOverflow = step > 0)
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

    /**
     * What the summary reads of [history]: no system prompts, and replies without their thinking and
     * the providers' own data. A provider leaves those out of a chat it is sent, but cannot once they
     * are quoted as text, and in a long run they can outgrow everything else together. Tool calls stay
     * whole: a `<think>` in one (a searched log, a written file) is not the reply's own thinking.
     */
    private fun readable(history: List<PromptTurn>): List<PromptTurn> = history.mapNotNull { turn ->
        when (turn.kind) {
            PromptTurnKind.SYSTEM -> null
            PromptTurnKind.ASSISTANT -> turn.withContent(
                ChatUtils.stripOpenAiResponsesReasoningMeta(
                    ChatUtils.stripGeminiThoughtSignatureMeta(withoutThinking(turn.content))
                )
            ).takeIf { it.content.isNotBlank() }
            else -> turn
        }
    }

    private fun withoutThinking(content: String): String {
        // Copied only from the first hidden part on: a reply can hold a written file of megabytes.
        var copy: StringBuilder? = null
        var wholeUntil = 0
        fun keep(start: Int, end: Int) {
            if (copy == null && start == wholeUntil) {
                wholeUntil = end
            } else {
                val out = copy ?: StringBuilder().append(content, 0, wholeUntil).also { copy = it }
                out.append(content, start, end)
            }
        }
        ChatUtils.visitOutsideThinking(content, object : ChatUtils.OutsideThinkingVisitor {
            override fun text(start: Int, end: Int) = keep(start, end)
            override fun toolBlock(start: Int, end: Int) = keep(start, end)
        })
        return (copy?.toString() ?: content.substring(0, wholeUntil)).trim()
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

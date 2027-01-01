package com.ai.assistance.operit.api.chat

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.TokenCacheManager
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito

class RequestInputUsageTest {
    private val history = listOf(PromptTurn(PromptTurnKind.USER, "question"))
    private fun usage(input: Long? = null, complete: Boolean = false) =
        ProviderUsageSnapshot(totalInputTokens = input, completeSnapshot = complete, source = "test")

    @Test fun serverTotalIncludesCachedInputWithoutAddingItAgain() {
        val tracker = RequestInputUsage(history, null)
        assertNull(tracker.baseline(history, null))
        tracker.report(usage(460000).copy(cachedInputTokens = 450000), 1)
        assertEquals(460000L to 1, tracker.baseline(history + PromptTurn(PromptTurnKind.ASSISTANT, "new reply"), null))
        assertNull(tracker.baseline(listOf(PromptTurn(PromptTurnKind.USER, "compressed")), null))
    }

    @Test fun partialUpdatesKeepInputButNewAttemptsAndFullUnknownUsageDoNot() {
        val tracker = RequestInputUsage(history, null)
        tracker.report(usage(123), 1)
        tracker.report(usage().copy(outputTokens = 20), 1)
        assertEquals(123L to 1, tracker.baseline(history, null))
        tracker.report(usage(), 2)
        assertNull(tracker.baseline(history, null))
        tracker.report(usage(999), 1)
        assertNull(tracker.baseline(history, null))
        tracker.report(usage(456), 2)
        tracker.report(usage(complete = true), 2)
        assertNull(tracker.baseline(history, null))
    }

    /** Counts from a log: the next turn's estimate, scaled, is what the server then answered. */
    @Test fun anEstimateScaledByTheLastAnswerMatchesTheServersCount() {
        val tracker = RequestInputUsage(history, null, estimate = 247_579)
        assertNull(tracker.scale())
        tracker.report(usage(206_683), 1)
        assertEquals(206_792.0, 247_686 * tracker.scale()!!, 100.0)
    }

    @Test fun countsTooFarApartOrUnknownGiveNoScale() {
        assertNull(RequestInputUsage.scale(900, 100_000))
        assertNull(RequestInputUsage.scale(0, 100_000))
        assertNull(RequestInputUsage.scale(100_000, null))
    }

    /**
     * The last request before a compaction and the first one after it, from a log: the system prompt and
     * tools, mostly Chinese, stay while the mostly English conversation goes, so an estimate scaled by
     * the first only matches the second when both kinds of text are counted about right.
     */
    @Test fun anEstimateScaledBeforeACompactionStillMatchesAfterIt() {
        Mockito.mockStatic(AppLogger::class.java).use {
            fun estimate(chinese: Int, other: Int) = TokenCacheManager().calculateInputTokens(
                listOf("user" to "中".repeat(chinese) + "a".repeat(other)), updateState = false,
            )
            val scale = RequestInputUsage.scale(347_217, estimate(chinese = 85_275, other = 965_515))!!
            assertEquals(111_711.0, estimate(chinese = 64_717, other = 237_460) * scale, 3_000.0)
        }
    }
}

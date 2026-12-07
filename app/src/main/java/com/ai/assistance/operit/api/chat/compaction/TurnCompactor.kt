package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.core.chat.hooks.PromptTurn

/**
 * Compacts a chat while one of its turns keeps running, after OpenCode's compaction. The turn
 * checks it before each request it sends: from [ContextCompaction.precomputeFrom] on, the chat's
 * summary is written in the background and held, the same one a send between turns swaps in; it
 * is swapped in only once a request reaches the line (swapping earlier would throw away the
 * provider's prompt cache), and the turn waits there only when it is not written yet.
 *
 * The first summary of a turn covers the chat before the turn. The chat's held summary goes in
 * where it was written for, and what came after it stays word for word ([prepare], [planHeld],
 * [takeHeld]); without one that fits, a summary of the whole chat before the turn is written and
 * saved right before it ([takeReady], [await]). After that, a summary covers the request up to the
 * turn's latest reply, finished steps of the turn included, and that reply stays word for word
 * ([prepareSteps], [awaitSteps]); so a long turn can be compacted as often as it needs.
 */
interface TurnCompactor {
    /** The summary of the chat before the turn may still come; false once it was handed out, failed or is not needed. */
    val beforeTurnPending: Boolean

    /**
     * Starts the chat's background summary of the conversation before the turn, for a line at
     * [ceiling] tokens, unless the one held is being written, still fits, or failed too often.
     * The same one a send between turns uses, so it is kept when the turn ends. Never waits.
     */
    fun prepare(ceiling: Int)

    /**
     * Where the chat's held summary can go in this turn's request: [cut] is given the saved rows it
     * covers and leaves out ([dropped]) and the ones after it, kept word for word ([kept]), and returns
     * the index in the request where the kept ones start, or null when that cannot be told. Null when
     * there is no held summary that fits a line at [ceiling]. Changes nothing.
     */
    suspend fun planHeld(ceiling: Int, cut: (dropped: Set<Long>, kept: Set<Long>) -> Int?): HeldCut?

    /**
     * Waits for the planned summary when it is still being written, then, when [fits] says the
     * request made with its text comes under the line, saves it where it was written for and
     * returns that text; null, changing nothing, when it failed, does not fit or the chat changed.
     */
    suspend fun takeHeld(plan: HeldCut, fits: suspend (String) -> Boolean): String?

    /** That summary's text once it is saved before the turn; null while it is not ready. */
    suspend fun takeReady(): String?

    /** Waits for that summary, starting it when needed, saves it and returns its text; null when it failed. */
    suspend fun await(): String?

    /**
     * Starts a background summary of [history] before [anchor] (the start of the latest reply),
     * unless the one being held still fits: it still covers the start of [history] and leaves at
     * most [tailLimit] tokens after it. Never waits.
     */
    fun prepareSteps(history: List<PromptTurn>, anchor: Int, tailLimit: Int)

    /** The held summary of the start of [history] when it is written and still fits; null otherwise. */
    fun takeReadySteps(history: List<PromptTurn>, tailLimit: Int): StepSummary?

    /**
     * A summary of the start of [history]: the held one while it still fits (see [prepareSteps]),
     * waited for when still being written; otherwise one of [history] before [anchor], written now.
     * Null when it failed.
     */
    suspend fun awaitSteps(history: List<PromptTurn>, anchor: Int, tailLimit: Int): StepSummary?

    /** The turn is over: a summary of its steps no one will use stops. */
    fun endTurn()

    /** A summary covering the first [covered] entries of the request it was asked for. */
    class StepSummary(val covered: Int, val text: String)

    /** The chat's held summary, to go in before [index] of the request; [pending] while it is being written. */
    class HeldCut(val index: Int, val pending: Boolean, internal val held: Any, internal val fingerprint: Long)
}

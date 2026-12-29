package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The checkpoint a subagent's running turn writes in the background before its context reaches the
 * compaction line, so that it need not stop there and wait for one. It covers the request it was
 * started at; what the turn added since stays word for word after it.
 *
 * It is written only in a turn that itself grew past [ContextCompaction.precomputeFrom]. A subagent
 * asked again and again for short turns can begin each of them past that point and never reach the
 * line in most: writing one every time would cost far more than the one wait at the line.
 */
internal class CheckpointAhead {
    /** [covered] turns of the request and [inputs] of the turn's own inputs are in [text]. */
    class Ready(val covered: Int, val inputs: Int, val text: String)

    private class Held(val covered: List<PromptTurn>, val inputs: Int, val job: Deferred<String?>) {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val failed: Boolean
            get() = job.isCompleted && (job.isCancelled || job.getCompleted().isNullOrBlank())
    }

    private var held: Held? = null
    private var grewHere = false
    private var failures = 0
    private var ended = false

    /** A request of this turn was measured before the point where a checkpoint is started. */
    @Synchronized
    fun startedBelow() {
        grewHere = true
    }

    /**
     * Has [write] start a checkpoint of [history], which holds the first [inputs] inputs of the turn,
     * unless one is already there or two in a row failed. Never waits; [write] gives null for a failure.
     */
    @Synchronized
    fun prepare(history: List<PromptTurn>, inputs: Int, write: (List<PromptTurn>) -> Deferred<String?>) {
        if (ended || !grewHere) return
        held?.let {
            if (!it.failed) return
            held = null
            failures++
        }
        if (failures >= ContextCompaction.PRECOMPUTE_MAX_FAILURES) return
        val covered = history.toList()
        held = Held(covered, inputs, write(covered))
    }

    /**
     * Hands the checkpoint out at the line, waiting for it when it is still being written. Null when
     * there is none, it failed, [history] no longer starts with what it covers, or more than
     * [tailLimit] tokens came after it. Either way this one is used up.
     */
    suspend fun take(history: List<PromptTurn>, tailLimit: Int): Ready? {
        val current = synchronized(this) {
            grewHere = false
            failures = 0
            held.also { held = null }
        } ?: return null
        if (!ContextCompaction.coversStart(current.covered, history, tailLimit)) {
            current.job.cancel()
            return null
        }
        val text = try {
            current.job.await()
        } catch (e: CancellationException) {
            current.job.cancel()
            // Goes on when only the checkpoint was stopped, not the turn itself.
            currentCoroutineContext().ensureActive()
            null
        }
        return text?.takeIf { it.isNotBlank() }?.let { Ready(current.covered.size, current.inputs, it) }
    }

    /** The turn is over: a checkpoint no one will use stops. */
    @Synchronized
    fun end() {
        ended = true
        held?.job?.cancel()
        held = null
    }
}

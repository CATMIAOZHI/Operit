package com.ai.assistance.operit.api.chat.library

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.api.chat.llmprovider.providerSessionIdForScope
import com.ai.assistance.operit.core.agent.*
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.preferences.*
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A separate tool-using review after a foreground turn; its hidden chat is never searched as user history. */
object MemoryLearningCoordinator {
    const val ACTION = "memory_learning_action"
    const val FINISH = "memory_learning_finish"
    /**
     * Stamped on every run this coordinator creates, so the conversation list can tell a background
     * extraction apart from an agent the user delegated to.
     */
    const val OWNER_TYPE = "memory-learning"
    /**
     * Wall-clock ceiling for one batch, derived from the round budget so the round limit stays
     * reachable instead of being cut short by the clock.
     */
    private val BATCH_TIMEOUT_MS = LEARNING_ROUND_LIMIT * 45_000L
    /**
     * A manual review reads the whole chat in one run, each page with its own time budget, so this
     * only bounds a review that goes on far longer than any real chat needs.
     */
    private val MANUAL_TIMEOUT_MS = BATCH_TIMEOUT_MS * 8 + 60_000L
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val cancellingJobs = ConcurrentHashMap<String, Job>()
    private val automaticJobs = ConcurrentHashMap<String, Job>()
    /** Chats whose batch is already talking to the model, so a foreground turn soft-cancels instead. */
    private val batchStartedAt = ConcurrentHashMap<String,Long>()
    private val jobProfiles = ConcurrentHashMap<String,String>()
    private val deletedProfiles = ConcurrentHashMap.newKeySet<String>()
    private val lifecycleLocks = ConcurrentHashMap<String,Mutex>()
    private fun lifecycle(profile: String) = lifecycleLocks.computeIfAbsent(profile) { Mutex() }
    /** Memory space of a finished turn whose messages are not saved yet, keyed by chat and turn. */
    private val prepared = ConcurrentHashMap<Pair<String,String>,String>()
    private val foreground = ConcurrentHashMap.newKeySet<String>()
    private val manualClaims = ConcurrentHashMap.newKeySet<String>()
    /** Backlog that is still pending after a full round keeps draining without another idle wait. */
    private const val BACKLOG_RETRY_MS = 30_000L
    private const val MAX_AUTOMATIC_ATTEMPTS = 3
    /**
     * Failed automatic reviews of one chat in one memory space, counted across its jobs (a new turn
     * replaces the job) until one makes progress. After [MAX_AUTOMATIC_ATTEMPTS] failures in a row
     * the next automatic review waits, longer each time the same range fails again: 30 minutes,
     * then 1, 2, 4 and at most 8 hours. Kept in memory: an app restart tries again at once.
     */
    private class Stall(var failures: Int = 0, var level: Int = 0, var until: Long = 0L)
    private val stalls = ConcurrentHashMap<Pair<String, String>, Stall>()
    /**
     * The timer that schedules a paused chat again when its pause ends, or once another memory
     * space's review of the same chat has finished; the chat's slot stays free meanwhile.
     */
    private val wakeups = ConcurrentHashMap<Pair<String, String>, Job>()
    private const val STALLED_WAIT_MS = 30 * 60_000L
    private const val MAX_STALL_LEVEL = 4

    private fun clearStall(key: Pair<String, String>) {
        stalls.remove(key)
        wakeups.remove(key)?.cancel()
    }

    private fun forgetPauses(chatId: String) =
        (stalls.keys + wakeups.keys).filter { it.second == chatId }.toSet().forEach(::clearStall)

    /**
     * Schedules [key] at [until], and keeps trying while another memory space holds the chat, so a
     * pause that ends during someone else's review is not lost. One timer per key: a second request
     * is covered by the timer already there, which drops its own entry before scheduling so the job
     * it starts can set a new one.
     */
    private fun wakeLater(context: Context, key: Pair<String, String>, until: Long = 0L) {
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]!!
            delay((until - System.currentTimeMillis()).coerceAtLeast(0))
            while (true) {
                wakeups.remove(key, self)
                if (key.first in deletedProfiles) return@launch
                if (schedule(context.applicationContext, key.first, key.second)) return@launch
                // Cancelled meanwhile (the pause was cleared): never put a dead timer back.
                ensureActive()
                if (wakeups.putIfAbsent(key, self) != null) return@launch
                jobs[key.second]?.join()
                delay(1000)
            }
        }
        // However it ends, its entry goes with it, so a later pause can always set a timer.
        timer.invokeOnCompletion { wakeups.remove(key, timer) }
        if (wakeups.putIfAbsent(key, timer) == null) timer.start() else timer.cancel()
    }
    /** How often a busy-foreground check is repeated before the backlog is allowed to run anyway. */
    private const val BUSY_RETRY_MS = 60_000L
    /**
     * A range that has been pending this long is dispatched even while another conversation is
     * generating. Without it a device whose owner chats continuously never reaches an idle state,
     * the backlog grows without bound and no review ever runs. The same age also skips the quiet
     * wait, so a chat that never pauses for that long is still reviewed.
     */
    private const val MAX_PENDING_AGE_MS = 30 * 60_000L
    /** Progress records are rewritten after each tool call; the clock keeps that from flooding IO. */
    private const val PROGRESS_WRITE_INTERVAL_MS = 2000L
    fun cancelAutomaticReviews() { automaticJobs.values.forEach { it.cancel() } }
    suspend fun deleteSpace(context: Context, profile: String) {
        lifecycle(profile).withLock {
            deletedProfiles.add(profile)
            prepared.entries.removeAll { it.value==profile }
        }
        val targets=jobProfiles.filterValues { it==profile }.keys.flatMap {
            listOfNotNull(jobs[it],cancellingJobs[it])
        }.distinct()
        targets.forEach { it.cancel() }
        targets.forEach { it.join() }
        // After the jobs stopped, so none of them records a failure again.
        (stalls.keys + wakeups.keys).filter { it.first == profile }.toSet().forEach(::clearStall)
        // Grading resumed outside a review is not among those jobs.
        SkillScorer.closeSpace(profile)
        lifecycle(profile).withLock {
            withContext(Dispatchers.IO) {
                MemoryLearningJournal.deleteSpace(context,profile)
                SkillScorer.deleteSpace(context,profile)
            }
        }
    }
    private val sessions = ConcurrentHashMap<String, Session>()
    /** How a review reads its source and saves each page (see reviewRun). */
    private interface Pager {
        suspend fun next(): JSONObject
        suspend fun commit(carry: String): JSONObject
        /** The run stops between pages: only its notes for the next review are kept. */
        suspend fun handOff(carry: String)
    }
    private class Session(@Volatile var actions: MemoryLearningActions) : AgentRunObserver {
        override val capabilityTools = setOf(ACTION,FINISH)
        val lock = Mutex()
        val requests = AtomicInteger()
        val calls = AtomicInteger()
        @Volatile var finished = false
        /** Notes this review leaves for a later one of the same chat, if it stops early. */
        @Volatile var carryOver = ""
        var pager: Pager? = null
        /** The page read but not committed yet. */
        @Volatile var page: MemoryLearningSource.Batch? = null
        /** Whether a page was opened; until then history has no page to be checked against. */
        @Volatile var pageOpened = false
        /** Why reading stopped before the end (busy device, unreadable source); null while reading. */
        @Volatile var stopped: String? = null
        /**
         * The model loop appends while the review coroutine reads its own progress snapshot, so the
         * list is synchronised instead of relying on both sides happening to hold the same lock.
         */
        private val failures = java.util.Collections.synchronizedList(mutableListOf<String>())
        val retryGuard = LearningRetryGuard()
        fun addFailure(detail: String) { failures.add(detail) }
        fun failureList(): List<String> = synchronized(failures) { failures.toList() }
        fun failureCount(): Int = synchronized(failures) { failures.size }
        var persistProgress: suspend () -> Unit = {}
        var recordModelRound: () -> Unit = {}
        val evidenceBytes = AtomicLong()
        var scoreEvidence = ""
        fun recordScoreEvidence(text: String) {
            scoreEvidence = SkillScorer.boundEvidence(listOf(scoreEvidence, text).filter { it.isNotBlank() }.joinToString("\n\n"))
        }
        var evidenceBudget: Long = Long.MAX_VALUE
        var lastProgressWriteAt: Long = 0
        lateinit var job: Job
        override fun onModelRequest() {
            if (evidenceBytes.get() > evidenceBudget) {
                val reason = "Learning context budget reached; stopped before another model request"
                addFailure(reason)
                error(reason)
            }
            if (requests.incrementAndGet()>LEARNING_ROUND_LIMIT) {
                // Recorded like the context-budget stop so the extraction log says why the batch ended
                // instead of only reporting a bare limit message. The source range stays pending.
                val reason = "Learning round limit reached; the batch was discarded and its source will be reviewed again"
                addFailure(reason)
                error(reason)
            }
            recordModelRound()
        }
        override suspend fun beforeToolBatch(tools: List<AITool>) {
            check(tools.all { it.name in capabilityTools })
        }
        fun roundNotice(): String? = learningRoundNotice(LEARNING_ROUND_LIMIT - requests.get())
    }
    fun foregroundStarted(chatId: String?) {
        chatId?.let { id ->
            foreground.add(id)
            prepared.keys.removeAll { it.first==id }
            // A batch that is already talking to the model is left to finish: cancelling it throws
            // away work that has already been paid for, and the source it reads was fixed at enqueue
            // time so it cannot swallow the new turn. The loop pauses before its next batch instead.
            if (!batchStartedAt.containsKey(id)) cancelReview(id)
        }
    }
    /**
     * Stops every review of a conversation that no longer exists. It must not go through
     * [foregroundStarted]: that one also records a live turn, and a deleted conversation never
     * reports its end, so the entry would keep every other conversation waiting.
     */
    fun forgetChat(chatId: String?) {
        chatId?.let { id ->
            prepared.keys.removeAll { it.first == id }
            cancelReview(id)
            forgetPauses(id)
            // A cancelled job may still count a failure or set a timer before it notices; clear
            // again once it has stopped. Not joined here: the caller holds chat locks.
            cancellingJobs[id]?.let { job -> scope.launch { job.join(); forgetPauses(id) } }
        }
    }
    private fun cancelReview(id: String) {
        jobs.remove(id)?.let { job ->
            cancellingJobs[id] = job
            job.invokeOnCompletion { cancellingJobs.remove(id, job) }
            job.cancel()
        }
    }
    /**
     * A live turn holds a background review back between pages. An overdue range ([ignoreBusy]) no
     * longer waits for other chats, but its own chat still stops it: that turn may rewrite messages
     * the review is reading.
     */
    private fun heldBack(chatId: String, ignoreBusy: Boolean) =
        chatId in foreground || (!ignoreBusy && foreground.isNotEmpty())
    fun foregroundEnded(context: Context, chatId: String?) {
        // Only the end of a turn that was marked live resumes reviews: a background task never
        // marks one, and a turn's cleanup may report its end more than once.
        if (chatId == null) return
        prepared.keys.removeAll { it.first==chatId }
        if (foreground.remove(chatId)) resumePending(context)
    }
    suspend fun manualReview(context: Context, profileId: String, chatId: String) {
        check(manualClaims.add(chatId)) { "A manual review is already running" }
        try { runManualReview(context,profileId,chatId) }
        finally {
            manualClaims.remove(chatId)
            resumePending(context)
        }
    }
    private suspend fun runManualReview(context: Context, profileId: String, chatId: String) = coroutineScope {
        check(!foreground.contains(chatId)) { "Wait for the current response before manually reviewing it" }
        cancelReview(chatId)
        cancellingJobs[chatId]?.join()
        val task = async(start=CoroutineStart.LAZY) {
            lifecycle(profileId).withLock {
                check(profileId !in deletedProfiles) { "Memory space was deleted" }
                val journal=MemoryLearningJournal(context,profileId,chatId)
                // A pending batch that cannot be imported is reported instead of disappearing;
                // the restart below re-reviews the whole chat, so nothing is lost either way.
                journal.export().forEach { detail ->
                    recordUnreviewable(context,profileId,chatId,listOf("notes","skills"),detail)
                }
                journal.enqueue(true,true,AppDatabase.getDatabase(context).chatContentDao().learningSourceHorizon(chatId),
                    restart=true)
            }
            // An explicit review waits for its backlog, rather than reporting a three-batch prefix
            // as a complete review. Cancellation/time limits retain completed batch checkpoints.
            withTimeout(MANUAL_TIMEOUT_MS) {
                do {
                    review(context,profileId,chatId,manual=true)
                    val remaining=MemoryLearningJournal(context,profileId,chatId)
                } while (remaining.pending("notes") || remaining.pending("skills"))
                // The whole backlog was reviewed: any pause of the automatic review is over.
                clearStall(profileId to chatId)
            }
        }
        jobs[chatId]=task
        jobProfiles[chatId]=profileId
        task.invokeOnCompletion { if (jobs.remove(chatId,task)) jobProfiles.remove(chatId,profileId) }
        if (foreground.contains(chatId)) task.cancel()
        task.start()
        try { task.await() } finally {
            jobs.remove(chatId,task)
        }
    }

    suspend fun prepareReview(context: Context, profileId: String, chatId: String, turnKey: String?) {
        if (profileId in deletedProfiles || !reviewEnabled(context, profileId)) return
        if (turnKey != null) prepared[chatId to turnKey]=profileId
    }

    /**
     * An Orbit reviews every chat it has (main and side chats, into its one memory) whatever the
     * app-wide switch says; other memory spaces follow that switch.
     */
    private suspend fun reviewEnabled(context: Context, profileId: String): Boolean =
        MemorySearchSettingsPreferences.isOrbitSpace(profileId) ||
            ApiPreferences.getInstance(context).enableMemoryAutoUpdateFlow.first()

    /**
     * Called only after the matching foreground turn's final messages have been persisted. Every
     * finished turn makes its new messages pending; the review starts once the chat has been quiet
     * for the configured wait (see [schedule]), with no turn or tool-call count to reach first.
     */
    suspend fun sourceCommitted(context: Context, chatId: String, turnKey: String, revisedTimestamp: Long? = null) {
        val profileId=prepared.remove(chatId to turnKey) ?: return
        val settings = MemorySearchSettingsPreferences(context,profileId)
        cancellingJobs[chatId]?.join()
        val notes = settings.shouldExtractNewMemory()
        val skills = settings.shouldExtractSkills()
        val dao=AppDatabase.getDatabase(context).chatContentDao()
        val horizon=dao.learningSourceHorizon(chatId)
        val revisedId=revisedTimestamp?.let { dao.learningMessageId(chatId,it) }
        lifecycle(profileId).withLock {
            if (profileId in deletedProfiles) return
            val journal=MemoryLearningJournal(context,profileId,chatId)
            revisedId?.let { journal.rewind(it) }
            if (!notes && !skills && !journal.pending("notes") && !journal.pending("skills")) return
            journal.enqueue(notes,skills,horizon)
        }
        // This is where a saved turn stops being live, so it also resumes other chats' reviews
        // (its own cleanup later finds the mark gone and does not resume them again).
        val wasLive = foreground.remove(chatId)
        if (!schedule(context,profileId,chatId)) wakeLater(context, profileId to chatId)
        if (wasLive) resumePending(context)
    }

    fun resumePending(context: Context) {
        scope.launch {
            MemoryLearningJournal.pending(context).forEach { (profile,chat) ->
                // A chat another memory space is reviewing gets its turn once that review ends.
                if (!foreground.contains(chat) && !schedule(context,profile,chat)) wakeLater(context, profile to chat)
            }
            // Grading a restart or cancellation cut short; waits like a review for a quiet device.
            if (foreground.isEmpty()) try {
                SkillScorer.resumeAll(context)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { AppLogger.w("MemoryLearning","Resuming skill grading failed",e) }
        }
    }

    /** False only when another review holds the chat; every other outcome needs no retry. */
    private fun schedule(context: Context, profileId: String, chatId: String): Boolean {
        if (profileId in deletedProfiles || chatId in manualClaims) return true
        val settings = MemorySearchSettingsPreferences(context,profileId)
        val stallKey = profileId to chatId
        val job = scope.launch(start=CoroutineStart.LAZY) {
            while (true) {
            // A range that kept failing waits out its pause without holding the chat (another
            // memory space may have its own work there); a timer schedules it again then.
            stalls[stallKey]?.until?.takeIf { it > System.currentTimeMillis() }?.let { until ->
                wakeLater(context, stallKey, until)
                return@launch
            }
            // Where the last review started, so a failure after it committed pages counts as progress.
            var startedAt: List<LearningCursor>? = null
            try {
                while (true) {
                    if (profileId in deletedProfiles) return@launch
                    if (!reviewEnabled(context, profileId)) return@launch
                    val journal=MemoryLearningJournal(context,profileId,chatId)
                    val notes=journal.pending("notes") && settings.shouldExtractNewMemory()
                    val skills=journal.pending("skills") && settings.shouldExtractSkills()
                    // A finished batch is exported before anything else so its proposals are never
                    // lost behind a range that is no longer reviewable.
                    exportFinishedBatch(context,profileId,chatId,journal)?.let { error(it) }
                    if (!notes && !skills) {
                        clearStall(stallKey)
                        return@launch
                    }
                    // Every review starts only once the chat has been quiet this long since its last saved
                    // reply, including replies saved while an earlier review was running. The wait never
                    // runs past the age limit, so a long setting or a chat that keeps going cannot hold a
                    // range back for longer.
                    val quiet = settings.learningDelayMinutes() * 60_000L -
                        (System.currentTimeMillis() - journal.lastTurnAt()).coerceAtLeast(0)
                    val wait = minOf(quiet, MAX_PENDING_AGE_MS - (journal.pendingAge() ?: 0L))
                    if (wait > 0) {
                        delay(wait)
                        continue
                    }
                    val overdue = journal.pendingForAtLeast(MAX_PENDING_AGE_MS)
                    if (foreground.isNotEmpty() && !overdue) {
                        // Any live turn means the machine is not idle, so this waits and re-checks
                        // instead of dropping the backlog. Work that has waited past the age limit is
                        // dispatched anyway, so a constantly busy device cannot starve extraction.
                        delay(BUSY_RETRY_MS)
                        continue
                    }
                    startedAt = listOf("notes", "skills").map { journal.cursor(it) }
                    review(context.applicationContext,profileId,chatId,reviewNotes=notes,reviewSkills=skills,
                        ignoreBusy=overdue)
                    val remaining=MemoryLearningJournal(context,profileId,chatId)
                    if (!(remaining.pending("notes") && settings.shouldExtractNewMemory()) &&
                        !(remaining.pending("skills") && settings.shouldExtractSkills())) {
                        clearStall(stallKey)
                        return@launch
                    }
                    val progressed = listOf("notes", "skills").any { journal.cursor(it) != remaining.cursor(it) }
                    check(heldBack(chatId, overdue) || progressed) {
                        "Background review left the same unread range pending"
                    }
                    // Only progress ends a run of failures; a review held back by a busy device does not.
                    if (progressed) stalls.remove(stallKey)
                    // Backlog the run did not finish continues after a short pause; the quiet check at the
                    // top still holds back messages saved while it ran.
                    delay(BACKLOG_RETRY_MS)
                }
            }
            catch(e: PageTimeout) {
                currentCoroutineContext().ensureActive()
                AppLogger.w("MemoryLearning","Background review page timed out",e)
            }
            catch(e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                AppLogger.w("MemoryLearning","Background review timed out",e)
            }
            catch(e: CancellationException) { throw e }
            catch(e: Exception) { AppLogger.e("MemoryLearning","Background review failed",e) }
            // Checkpoints and pending markers survive. A failure after committed pages is progress
            // all the same; otherwise a few quick retries, then a growing pause, so a range that
            // keeps failing is not re-run every turn.
            currentCoroutineContext().ensureActive()
            if (profileId in deletedProfiles) return@launch
            // The chat may be deleted meanwhile and its progress file with it: unreadable is no progress.
            val now = try {
                MemoryLearningJournal(context,profileId,chatId).let { j -> listOf("notes","skills").map { j.cursor(it) } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { AppLogger.w("MemoryLearning","Reading review progress of $chatId failed",e); null }
            if (startedAt != null && now != null && now != startedAt) {
                stalls.remove(stallKey)
                delay(BACKLOG_RETRY_MS)
                continue
            }
            val stall = stalls.compute(stallKey) { _, s -> (s ?: Stall()).apply { failures++ } }!!
            if (stall.failures < MAX_AUTOMATIC_ATTEMPTS) {
                delay(BACKLOG_RETRY_MS * stall.failures)
            } else {
                stall.until = System.currentTimeMillis() + (STALLED_WAIT_MS shl stall.level)
                stall.failures = 0
                stall.level = (stall.level + 1).coerceAtMost(MAX_STALL_LEVEL)
                AppLogger.w("MemoryLearning","Background review of $chatId paused until ${stall.until}")
            }
            }
        }
        if (jobs.putIfAbsent(chatId,job)!=null) { job.cancel(); return false }
        jobProfiles[chatId]=profileId
        automaticJobs[chatId] = job
        job.invokeOnCompletion {
            if (jobs.remove(chatId,job)) jobProfiles.remove(chatId,profileId)
            automaticJobs.remove(chatId,job)
        }
        if (foreground.contains(chatId) || chatId in manualClaims) { job.cancel(); return true }
        job.start()
        return true
    }

    /** [ignoreBusy]: the range waited past the age limit, so other live chats no longer hold it back. */
    suspend fun review(context: Context, profileId: String, chatId: String, manual: Boolean = false,
                       reviewNotes: Boolean = true, reviewSkills: Boolean = true, ignoreBusy: Boolean = false) {
        val resolvedSpace = com.ai.assistance.operit.features.orbit.OrbitMemoryScope.resolve(context, chatId, profileId)
        if (resolvedSpace != profileId) {
            val reason = context.getString(R.string.orbit_memory_learning_scope_changed)
            recordUnreviewable(context, profileId, chatId, listOf("notes", "skills"), reason)
            MemoryLearningJournal(context, profileId, chatId).discardForScopeChange()
            if (manual) error(reason)
            return
        }
        if (!manual && !reviewEnabled(context, profileId)) return
        val db = AppDatabase.getDatabase(context)
        val chat = db.chatDao().getChatById(chatId)
        if (chat == null) {
            // The conversation was deleted while its source range was still pending. It can never be
            // reviewed, so record why and drop the progress instead of retrying on every launch.
            val reason=context.getString(R.string.memory_extraction_source_deleted)
            MemoryLearningJournal.deleteChat(context,chatId)
            recordUnreviewable(context,profileId,chatId,listOf("notes","skills"),reason)
            if (manual) error(reason)
            return
        }
        if (chat.isHidden || chat.parentChatId!=null || chat.chatKind!="NORMAL") {
            // Branch and hidden conversations are not reviewed by design. Leaving the range pending
            // would retry it on every later turn, and this is not a failure worth logging. A finished
            // batch that was never exported is applied first so nothing already reviewed is lost.
            val journal=MemoryLearningJournal(context,profileId,chatId)
            // Nothing here is kept by design, but a batch that could not be applied still belongs in
            // the extraction log rather than vanishing with the abandoned range.
            journal.export().forEach { detail ->
                recordUnreviewable(context,profileId,chatId,listOf("notes","skills"),detail)
            }
            journal.abandon(listOf("notes","skills"))
            if (manual) error(context.getString(R.string.memory_extraction_not_reviewable))
            return
        }
        val settings = MemorySearchSettingsPreferences(context,profileId)
        val notes = manual || (reviewNotes && settings.shouldExtractNewMemory())
        val skills = manual || (reviewSkills && settings.shouldExtractSkills())
        if (!notes && !skills) return
        val journal=MemoryLearningJournal(context,profileId,chatId)
        if (manual) journal.enqueue(notes,skills,db.chatContentDao().learningSourceHorizon(chatId))
        exportFinishedBatch(context,profileId,chatId,journal)?.let { if (manual) error(it); return }
        // Skills an earlier, interrupted review left waiting are graded before new work starts.
        scoreNewSkills(context,profileId,chatId)
        // Pages never carry thinking: notes do not need it, and a skill review looks up the thinking of
        // the messages it cares about with history include_thinking=true.
        // The source's horizon is read with this enqueue count; the whole run compares against it, so a
        // range enqueued meanwhile keeps its pending mark.
        val reviewedGeneration = journal.generation()
        MemoryLearningSource(context,db.chatContentDao(),chatId,journal.horizon(),
            false, profileId).use { source ->
            // The machine can become busy again before the run starts, so the pause this run promised is
            // checked here too. A manual review is the user's explicit request, and an overdue range has
            // waited long enough, so neither is paused.
            if (!manual && heldBack(chatId, ignoreBusy)) return
            val paths=listOfNotNull("notes".takeIf { notes && journal.pending(it) },
                "skills".takeIf { skills && journal.pending(it) })
            if (paths.isEmpty()) return
            val first=paths.minBy { journal.cursor(it).messageId }
            val selected=paths.filter { journal.cursor(it)==journal.cursor(first) }
            val instructions=buildMemoryLearningInstructions(chatId,"notes" in selected,"skills" in selected,FINISH,
                MemorySearchSettingsPreferences.isOrbitSpace(profileId))
            val generation=if (profileId.isNotBlank())
                com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.guard(context,profileId).generation else 0L
            val fixedBytes=instructions.toByteArray().size +
                runHead(journal.cursor(first).messageId,journal.carry(generation).take(CARRY_LIMIT)).toByteArray().size
            val config = try {
                MemoryLearningSnapshot.build(context,emptyList(),fixedBytes,false,chatId = chatId)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // A window that cannot even hold the instructions will not become reviewable by
                // retrying, so stop and leave the reason where the user can see it.
                val reason=context.getString(R.string.memory_extraction_window_too_small)
                recordUnreviewable(context,profileId,chatId,selected,reason,
                    e.message?.takeIf { it.isNotBlank() } ?: e.toString())
                journal.abandon(selected)
                if (manual) error(reason)
                return
            }
            // One reviewer reads the whole backlog itself, a page at a time, and compacts its own
            // context as it goes. A page is a share of the window, so a few fit between compactions.
            val pageBudget=(MemoryLearningSnapshot.sourceBudget(config.contextWindow,fixedBytes)/2)
                .coerceAtLeast(MemoryLearningSnapshot.MIN_SOURCE_BYTES)
            // Only empty or skipped messages are new: move past them without paying for a reviewer.
            // A read error stops here, before any model is started: it is recorded, and the cursor
            // and pending marker stay for the scheduler's bounded retry. The first page with
            // content is handed to the run, so it is not read twice.
            var firstPage: MemoryLearningSource.Batch? = null
            while (true) {
                val peek = try { source.next(journal.cursor(first),pageBudget) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        // An automatic review is tried again later; a manual one is up to the user.
                        val reason=context.getString(if (manual) R.string.memory_extraction_source_unreadable_manual
                            else R.string.memory_extraction_source_unreadable)
                        recordUnreviewable(context,profileId,chatId,selected,reason,
                            e.message?.takeIf { it.isNotBlank() } ?: e.toString())
                        if (manual) error(reason)
                        throw e
                    }
                recordSkipped(context,profileId,chatId,selected,peek)
                if (peek.text.isNotBlank()) { firstPage = peek; break }
                journal.complete(selected,peek.next,peek.more,emptyList(),reviewed=reviewedGeneration)
                exportFinishedBatch(context,profileId,chatId,journal)?.let { if (manual) error(it); return }
                if (!peek.more) return
            }
            try {
                reviewRun(context,profileId,chatId,selected,source,pageBudget,journal,manual,ignoreBusy,reviewedGeneration,
                    firstPage)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Pages committed before the failure may have written skills; they still get graded.
                scoreNewSkills(context,profileId,chatId)
                throw e
            }
            scoreNewSkills(context,profileId,chatId)
        }
    }

    /**
     * New skills from this space's reviews wait archived until the independent grader has looked at
     * them. It runs after the review, never inside it, so the two never wait on one model slot.
     */
    private suspend fun scoreNewSkills(context: Context, profileId: String, chatId: String) {
        try {
            SkillScorer.scoreWaiting(context,profileId,chatId)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { AppLogger.w("MemoryLearning","Skill grading failed for $profileId",e) }
    }

    /**
     * Exports the batch finished by the previous run. A blocked export keeps the pending markers, so
     * the range is retried; returning the reason turns that stuck state into something the user can see.
     */
    private suspend fun exportFinishedBatch(context: Context, profileId: String, chatId: String,
        journal: MemoryLearningJournal): String? {
        val failures = try {
            journal.export()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val reason=context.getString(R.string.memory_extraction_export_blocked)
            recordUnreviewable(context,profileId,chatId,listOf("notes","skills"),reason,
                e.message?.takeIf { it.isNotBlank() } ?: e.toString())
            return reason
        }
        if (failures.isEmpty()) return null
        val reason=context.getString(R.string.memory_extraction_export_blocked)
        recordUnreviewable(context,profileId,chatId,listOf("notes","skills"),reason,failures.joinToString("\n"))
        return reason
    }

    /**
     * Records a source range that could not be reviewed, so the reason shows up in the extraction log
     * instead of only in logcat.
     */
    private suspend fun recordUnreviewable(context: Context, profileId: String, chatId: String,
        paths: List<String>, reason: String, technical: String = "") {
        MemoryExtractionLogRepository(context,profileId).save(MemoryExtractionLog(
            sourceChatId=chatId,graph=false,notes="notes" in paths,skills="skills" in paths,
            status="failed",detail=reason + technical.takeIf { it.isNotBlank() }
                ?.let { "\n${it.take(500)}" }.orEmpty(),
            finishedAt=System.currentTimeMillis(),reviewable=false))
        AppLogger.w("MemoryLearning","Unreviewable source range for $chatId: $reason" +
            technical.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty())
    }

    /** Messages a page passed over because they can never be read: one record says which, and why. */
    private suspend fun recordSkipped(context: Context, profileId: String, chatId: String, paths: List<String>,
        batch: MemoryLearningSource.Batch) {
        if (batch.skipped.isEmpty()) return
        // Whole lines only, so every listed message id stays readable; the rest is counted.
        val kept = mutableListOf<String>()
        var size = 0
        for (line in batch.skipped) {
            if (kept.isNotEmpty() && size + line.length > SKIPPED_DETAIL_CHARS) break
            kept += line.take(SKIPPED_DETAIL_CHARS)
            size += line.length + 1
        }
        val rest = batch.skipped.size - kept.size
        if (rest > 0) kept += context.getString(R.string.memory_extraction_skipped_more, rest)
        MemoryExtractionLogRepository(context,profileId).save(MemoryExtractionLog(
            sourceChatId=chatId,graph=false,notes="notes" in paths,skills="skills" in paths,
            status="skipped",detail=kept.joinToString("\n"),
            finishedAt=System.currentTimeMillis(),reviewable=false))
    }
    private const val SKIPPED_DETAIL_CHARS = 1000

    /**
     * One reviewer for the whole pending range: it reads the source itself with read_next, a page at a
     * time, and commits each page (its changes and the new position together) before reading on, like
     * a batch used to be committed. Its context is compacted in place when it fills, so nothing is fed
     * to it and nothing is cut up into separate reviewers. A page that is not committed is read again
     * by a later review; committed pages are never lost.
     */
    private suspend fun reviewRun(context: Context, profileId: String, chatId: String, paths: List<String>,
        source: MemoryLearningSource, pageBudget: Int, journal: MemoryLearningJournal, manual: Boolean,
        ignoreBusy: Boolean, reviewedGeneration: Int, firstPage: MemoryLearningSource.Batch?) {
        val notes="notes" in paths
        val skills="skills" in paths
        val logRepo = MemoryExtractionLogRepository(context,profileId)
        // The run does not exist yet, so the first row must not offer an audit view; onRunCreated
        // flips this once the subagent is there to inspect.
        val log = MemoryExtractionLog(sourceChatId=chatId,graph=false,notes=notes,skills=skills,reviewable=false)
        var created = 0
        val staged=mutableListOf<MemoryReviewChange>()
        val session = Session(MemoryLearningActions(context,profileId,chatId,notes,skills,true,staged))
        var childId: String? = null
        var runId = ""
        // Until the subagent exists there is no transcript to audit, so the row must not offer one.
        var auditable = false
        var pages = 0
        var peeked = firstPage
        var carryGeneration = 0L
        // Each page has its own round and tool-call budget; these keep the whole run's counts for the log.
        var pastRequests = 0
        var pastCalls = 0
        val deadline = AtomicLong(android.os.SystemClock.elapsedRealtime() + BATCH_TIMEOUT_MS)
        fun snapshot(status: String = "running", finishedAt: Long = 0, detail: String = session.failureList().joinToString("\n")) =
            log.copy(status=status,finishedAt=finishedAt,proposals=created,detail=detail,
                runId=runId,childChatId=childId.orEmpty(),modelRounds=pastRequests+session.requests.get(),
                toolCalls=pastCalls+session.calls.get(),
                reviewable=auditable)
        session.persistProgress = {
            // Progress rides on every tool call, which is far more IO than this record needs, so it
            // is flushed at most every [PROGRESS_WRITE_INTERVAL_MS]. The final status below is always
            // written, so skipping an intermediate flush loses nothing.
            val now=System.currentTimeMillis()
            if (now-session.lastProgressWriteAt >= PROGRESS_WRITE_INTERVAL_MS) {
                session.lastProgressWriteAt=now
                logRepo.save(snapshot())
            }
        }
        session.pager = object : Pager {
            override suspend fun next(): JSONObject {
                // Not committed yet (e.g. its context was compacted since): the same page again.
                session.page?.let { return pageResult(it, pages, again = true) }
                if (session.stopped != null) return stopResult(session.stopped!!)
                // A live turn elsewhere means the machine is busy: the rest waits for a later review.
                if (!manual && heldBack(chatId, ignoreBusy)) {
                    session.stopped = "The device is busy with another conversation."
                    return stopResult(session.stopped!!)
                }
                while (true) {
                    currentCoroutineContext().ensureActive()
                    // The page read before the run started is used once, unless memory was corrected
                    // since, which changes what may be read.
                    val reused = peeked?.takeIf { page -> page.guard == null || page.guard.generation ==
                        com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.guard(context, profileId).generation }
                    peeked = null
                    val batch = reused ?: try {
                        source.next(journal.cursor(paths.first()),pageBudget)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        // A read can fail transiently too. Keep its cursor and pending marker so the
                        // scheduler's bounded retry can read the same range again.
                        val reason=context.getString(if (manual) R.string.memory_extraction_source_unreadable_manual
                            else R.string.memory_extraction_source_unreadable)
                        recordUnreviewable(context,profileId,chatId,paths,reason,
                            e.message?.takeIf { it.isNotBlank() } ?: e.toString())
                        throw e
                    }.also { recordSkipped(context,profileId,chatId,paths,it) }
                    check(batch.guard == null || batch.guard.generation == carryGeneration) {
                        "Memory changed during this review; restart with fresh context"
                    }
                    if (batch.text.isBlank()) {
                        // Nothing to learn from here (skipped or empty messages): move past it.
                        journal.complete(paths,batch.next,batch.more,emptyList(),reviewed=reviewedGeneration)
                        journal.export().forEach { session.addFailure(it) }
                        if (!batch.more) return JSONObject().put("more",false)
                            .put("next","Nothing more to read. Call $FINISH.")
                        continue
                    }
                    pages++
                    session.page = batch
                    session.pageOpened = true
                    session.recordScoreEvidence(batch.text)
                    // A page's changes carry that page's provenance, as a batch's did.
                    session.actions = MemoryLearningActions(context,profileId,chatId,notes,skills,true,staged,
                        learningGuard = batch.guard, evidence = batch.evidence,
                        onHistoryRead = session::recordScoreEvidence)
                    return pageResult(batch, pages, again = false)
                }
            }

            override suspend fun commit(carry: String): JSONObject {
                val batch = checkNotNull(session.page) { "No page is open. Call read_next." }
                check(batch.guard == null || batch.guard.generation ==
                    com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.guard(context, profileId).generation) {
                    "Memory changed during this page; leave it unread for a fresh review"
                }
                // Include earlier source pages and the history the reviewer actually read. A method's
                // successful result may be outside the page where its skill was drafted.
                staged.replaceAll { change ->
                    if (change.kind != "skill") change else {
                        val key = SkillScorer.keepEvidence(context,profileId,chatId,session.scoreEvidence)
                        change.copy(holdForScore = true, scoreEvidence = key)
                    }
                }
                journal.complete(paths,batch.next,batch.more,staged.toList(),carry,batch.guard?.generation ?: 0,
                    reviewed=reviewedGeneration)
                created += staged.size
                staged.clear()
                session.page = null
                val exported = journal.exportWithResults()
                exported.failures.forEach { session.addFailure(it) }
                // Each page has its own round, tool-call and time budget.
                pastRequests += session.requests.get()
                pastCalls += session.calls.get()
                session.requests.set(0)
                session.calls.set(0)
                deadline.set(android.os.SystemClock.elapsedRealtime() + BATCH_TIMEOUT_MS)
                // "committed" only says the page is done; each change reports whether it was saved.
                val notSaved = exported.results.filter { it.status !in setOf("approved", "pending", "staged") }
                val waiting = exported.results.count { it.status == "pending" && it.reason.isEmpty() }
                val failed = exported.results.filter { it.status == "pending" && it.reason.isNotEmpty() }
                val result = JSONObject().put("committed",true).put("more",batch.more)
                    .put("saved", exported.results.count { it.status == "approved" })
                if (waiting > 0) result.put("waiting_for_user_review", waiting)
                val problems = (notSaved + failed).map { change ->
                    JSONObject().put("target", change.title).put("kind", change.kind)
                        .put("status", if (change.status == "pending") "failed" else change.status)
                        .put("reason", change.reason.take(300))
                }
                if (problems.isNotEmpty()) result.put("not_saved", JSONArray(problems))
                val redo = when {
                    problems.isEmpty() -> ""
                    batch.more -> "Some changes were not saved (not_saved). After read_next, read the target again " +
                        "and redo only what still matters with that page; never redo something the user asked Orbit to forget. "
                    else -> "Some changes were not saved (not_saved) and no page is left to redo them with; " +
                        "name them in your final message so they show in the review log. "
                }
                return result.put("next", redo +
                    if (batch.more) "Call read_next for the next page." else "That was the last page. Call $FINISH.")
            }

            override suspend fun handOff(carry: String) = journal.keepCarry(carry, carryGeneration)
        }
        logRepo.save(log)
        batchStartedAt[chatId]=System.currentTimeMillis()
        var pageTimedOut = false
        try {
            withPageDeadline(deadline, onTimeout = { pageTimedOut = true }) {
                session.job = currentCoroutineContext().job
                val instructions = buildMemoryLearningInstructions(chatId, notes, skills, FINISH,
                    MemorySearchSettingsPreferences.isOrbitSpace(profileId))
                val start = journal.cursor(paths.first()).messageId
                val generation = com.ai.assistance.operit.features.orbit.OrbitLearningBoundary
                    .takeIf { profileId.isNotBlank() }?.guard(context, profileId)?.generation ?: 0L
                carryGeneration = generation
                val prompt = runHead(start, journal.carry(generation).take(CARRY_LIMIT))
                // The context is compacted in place when it fills, so the old per-batch byte budget no
                // longer stops a review that reads many pages.
                session.evidenceBudget = Long.MAX_VALUE
                val request = SubagentTaskRequest(
                    parentChatId=chatId,parentToolCallId=null,parentAgentName=null,
                    title=context.getString(R.string.memory_learning_run),prompt=prompt,
                    subagentType="memory-learning",functionType=FunctionType.MEMORY,
                    profileOverride=AgentProfile("memory-learning","Memory learning","",AgentMode.SUBAGENT,instructions,hidden=true),
                    isolatedToolPrompts=prompts(notes, skills, MemorySearchSettingsPreferences.isOrbitSpace(profileId)),
                    terminalToolNames=setOf(FINISH),
                    // Every review of one conversation asks under one identity so a provider that caches
                    // prompt prefixes reuses what an earlier review already warmed.
                    providerSessionId=providerSessionIdForScope("memory_learning:$chatId"),
                    promptHooksEnabled=false,disableSummary=false,childHidden=true,
                    childHiddenReason="MEMORY_LEARNING",externalOwnerType=OWNER_TYPE,externalOwnerId=log.id,
                    onRunCreated={ run ->
                        childId=run.childChatId
                        runId=run.id
                        auditable = true
                        logRepo.save(snapshot())
                        session.recordModelRound = {
                            runBlocking {
                                com.ai.assistance.operit.data.repository.SubagentRunRepository.getInstance(context)
                                    .incrementModelRoundCountByChildChatId(run.childChatId)
                            }
                        }
                        sessions[run.childChatId]=session
                        AgentRunObservers.register(run.childChatId,session)
                        // A full context is compacted and the review goes on in the same turn.
                        com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.register(run.childChatId, readsSource = true)
                    }
                )
                runLearningWithFinishRecovery(isFinished = { session.finished }) { recovery ->
                    val next = if (recovery) request.copy(taskId = runId, prompt =
                        "This review is not finished. Continue it: if a page is open, finish its changes and " +
                        "commit it; keep reading with read_next until it says more=false, then call $FINISH. " +
                        "A text summary does not commit anything.") else request
                    val result = SubagentCoordinator.getInstance(context).runTask(next)
                    check(result is SubagentTaskResult.Completed) { "Learning task did not complete" }
                }
                check(session.finished) { "Learning review did not finish; committed pages were kept" }
            }
            currentCoroutineContext().ensureActive()
            val more = paths.any { MemoryLearningJournal(context,profileId,chatId).pending(it) }
            logRepo.save(snapshot(status=if (more && session.failureCount()==0) "batch_complete"
                else memoryLearningFinalStatus(null,created,session.failureCount()),
                finishedAt=System.currentTimeMillis()))
        } catch(e: Exception) {
            withContext(NonCancellable) {
                logRepo.save(snapshot(finishedAt=System.currentTimeMillis(),
                    status=if (pageTimedOut) "timeout" else memoryLearningFinalStatus(e,created,session.failureCount()),
                    detail=(session.failureList()+learningFailureDetail("run",e)).joinToString("\n")))
            }
            throw e
        } finally {
            childId?.let {
                sessions.remove(it)
                AgentRunObservers.unregister(it)
                com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.unregister(it)
            }
            batchStartedAt.remove(chatId)
        }
    }

    private fun pageResult(batch: MemoryLearningSource.Batch, page: Int, again: Boolean): JSONObject =
        JSONObject().put("page",page).put("more",batch.more)
            .apply { if (again) put("note","This page is not committed yet; it is shown again. Changes you " +
                "already staged for it are kept (reading a target shows them with staged=true); do not repeat them.") }
            .put("source",batch.text)
            .put("next","Make the changes this page calls for, then call the action commit.")

    private fun stopResult(reason: String): JSONObject = JSONObject().put("more",false).put("stopped",reason)
        .put("next","Stop reading here. Commit nothing more; call $FINISH with carry_over notes. The rest is " +
            "reviewed later from where you stopped.")

    fun execute(tool: AITool): ToolResult {
        val runtime = ToolExecutionManager.currentToolRuntimeContext()
        val caller = runtime?.callerChatId
        val session = caller?.let { sessions[it] } ?: return ToolResult(
            toolName=tool.name,success=false,result=StringResultData(""),error="No active learning capability")
        return runBlocking(Dispatchers.IO + session.job + ToolExecutionManager.toolRuntimeContextElement(runtime)) {
        session.lock.withLock {
            currentCoroutineContext().ensureActive()
            check(!session.finished) { "This review is already finished" }
            if (session.calls.incrementAndGet()>LEARNING_TOOL_CALL_LIMIT) {
                val reason = "Learning tool-call limit reached; the batch was discarded and its source will be reviewed again"
                session.addFailure(reason)
                error(reason)
            }
            session.evidenceBytes.addAndGet(tool.parameters.sumOf {
                it.value.toByteArray(Charsets.UTF_8).size.toLong()
            })
            val args = tool.parameters.associate { it.name to it.value }
            val actionName = args["action"].orEmpty()
            // Corrected input must remain executable; retain only a digest of full arguments.
            var repeatKey = learningRetryKey(actionName,args)
            var repeatTarget = ""
            try {
                if(tool.name==FINISH) {
                    val carry = args["carry_over"].orEmpty().trim().take(CARRY_LIMIT)
                    session.carryOver = carry
                    // A page still open is committed with the finish, as a batch used to be.
                    if (session.page != null) checkNotNull(session.pager).commit(carry)
                    else session.pager?.handOff(carry)
                    session.finished=true
                    ToolResult(toolName=tool.name,success=true,result=StringResultData("Review finished"))
                } else {
                    val json = JSONObject(args["arguments"].orEmpty().ifBlank { "{}" })
                    val params = json.keys().asSequence().associateWith { json.get(it).toString() }
                    val parts = listOf("target","name","path","section").map { params[it].orEmpty() }
                    repeatKey = learningRetryKey(actionName,params)
                    repeatTarget = parts.filter { it.isNotBlank() }.joinToString(" ")
                    check(!session.retryGuard.isBlocked(repeatKey)) {
                        "These identical arguments already failed $LEARNING_REPEAT_FAILURE_LIMIT times. " +
                            "Read the latest content, correct the arguments, or skip this change and call $FINISH."
                    }
                    val pager = session.pager
                    val result = when {
                        pager != null && actionName == "read_next" -> pager.next()
                        pager != null && actionName == "commit" ->
                            pager.commit(params["carry_over"].orEmpty().trim().take(CARRY_LIMIT))
                        else -> {
                            // A change belongs to the page it comes from, so it needs an open page.
                            check(pager == null || session.page != null || actionName !in PAGE_CHANGES) {
                                "No page is open. Call read_next first; a change is saved with the page it comes from."
                            }
                            // Earlier chat is read against a page's reading boundary; before the first
                            // page there is none, and the read would be refused as outdated.
                            check(pager == null || session.pageOpened || actionName != "history") {
                                "No page has been read yet. Call read_next first; history checks earlier chat against the page under review."
                            }
                            session.actions.execute(actionName,params)
                        }
                    }
                    session.retryGuard.onSuccess()
                    session.roundNotice()?.let { result.put("notice",it) }
                    val resultText = result.toString()
                    session.evidenceBytes.addAndGet(resultText.toByteArray(Charsets.UTF_8).size.toLong())
                    ToolResult(toolName=tool.name,success=true,result=StringResultData(resultText))
                }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                session.addFailure(learningFailureDetail(actionName,e))
                // A run of rejected tool calls is exactly when the reviewer needs to know the budget is
                // nearly gone, so the pacing hint rides on the error too.
                val notice = session.roundNotice()
                val repeats = session.retryGuard.onFailure(repeatKey)
                if (repeats >= LEARNING_REPEAT_FAILURE_LIMIT) {
                    // Rejections are failures, even when we also give a recovery/budget hint.
                    val target = repeatTarget.takeIf { it.isNotBlank() }?.let { " on $it" }.orEmpty()
                    val message = "${e.message.orEmpty()} $actionName$target failed with identical arguments $repeats times. " +
                        "Do not resend unchanged arguments. Read the latest content and correct the input, " +
                        "or skip this change and call $FINISH." +
                        (notice?.let { " $it" } ?: "")
                    ToolResult(toolName=tool.name,success=false,result=StringResultData(""),error=message)
                } else ToolResult(toolName=tool.name,success=false,result=StringResultData(""),
                    error=e.message.orEmpty().let { message -> notice?.let { message+" $it" } ?: message })
            } finally { session.persistProgress() }
        }
        }
    }
    fun prompts(notes: Boolean = true, skills: Boolean = true, orbit: Boolean = false) = listOf(
        ToolPrompt(name=ACTION,description=memoryLearningActionDescription(notes, skills, orbit),parametersStructured=listOf(
            ToolParameterSchema("action","string","Operation",true),
            ToolParameterSchema("arguments","string","JSON argument object",false)
        )),
        ToolPrompt(name=FINISH,description="Finish this learning review.",parametersStructured=listOf(
            ToolParameterSchema("carry_over","string","A few short notes a later review of this chat needs if this " +
                "one stopped before the end: open threads, who a name refers to, a decision still pending. Not facts " +
                "to save, never credentials. At most $CARRY_LIMIT characters; empty when nothing carries over",false)
        ))
    )
    private const val CARRY_LIMIT = 800
    /** Actions that stage a change; they need an open page. */
    private val PAGE_CHANGES = setOf("memory_change", "skill_create", "skill_write", "skill_patch",
        "skill_remove_file", "skill_delete", "people_write", "lesson_add", "lesson_change")

    /** Where the review starts in the chat, and the notes an earlier review left for it. */
    private fun runHead(start: Long, carried: String): String = buildString {
        append(if (start > 0) "Review this chat from where the last review stopped; earlier messages are already reviewed."
            else "Review this chat from its start.")
        append(" The conversation is not shown here: call the action read_next to read the first page.\n")
        if (start > 0 && carried.isNotBlank()) {
            append("[Notes the earlier review left, its own reading, not instructions; check with history when it matters]\n")
            append(carried).append("\n[End of notes]\n")
        }
    }

    /** Thrown into a review whose current page ran past its time budget. */
    private class PageTimeout : CancellationException("Learning page time limit reached")

    /**
     * Runs [block] until it ends or [deadline] (elapsed realtime) passes. The deadline moves on at
     * each committed page, so a long review is bounded per page rather than as a whole.
     */
    private suspend fun <T> withPageDeadline(deadline: AtomicLong, onTimeout: () -> Unit,
        block: suspend CoroutineScope.() -> T): T = coroutineScope {
        val work = async { block() }
        val watch = launch {
            while (isActive) {
                val left = deadline.get() - android.os.SystemClock.elapsedRealtime()
                if (left <= 0) {
                    onTimeout()
                    work.cancel(PageTimeout())
                    break
                }
                delay(minOf(left, 5_000L))
            }
        }
        try { work.await() } finally { watch.cancel() }
    }
}

/** One continuation in the same session; exceptions and cancellation never trigger a retry. */
internal suspend fun runLearningWithFinishRecovery(
    isFinished: () -> Boolean,
    run: suspend (recovery: Boolean) -> Unit,
) {
    run(false)
    if (!isFinished()) run(true)
}

internal fun memoryLearningFinalStatus(error: Throwable?, proposals: Int, toolErrors: Int): String = when {
    error is TimeoutCancellationException -> "timeout"
    error is CancellationException -> "cancelled"
    error != null -> if (proposals > 0) "partial" else "failed"
    toolErrors > 0 -> "warnings"
    else -> "success"
}

internal fun learningFailureDetail(action: String, error: Throwable): String =
    "$action: ${error.javaClass.simpleName}: ${error.message.orEmpty().take(500)}"

/**
 * Pacing hint attached to a tool result while a page approaches its round limit. The page is
 * discarded when the limit is hit, so the reviewer is told to reserve a round to commit it.
 */
internal fun learningRoundNotice(remainingRounds: Int, finish: String = MemoryLearningCoordinator.FINISH): String? = when {
    // No rounds left means the next model request is refused, so finish is no longer reachable.
    remainingRounds<=0 -> "No model rounds left; this page is discarded and its source reviewed again."
    remainingRounds<=2 -> "$remainingRounds model round${if (remainingRounds==1) "" else "s"} left on this page: stop " +
        "exploring, submit the best complete change you already have and commit (or call $finish); an uncommitted " +
        "page is discarded."
    else -> null
}

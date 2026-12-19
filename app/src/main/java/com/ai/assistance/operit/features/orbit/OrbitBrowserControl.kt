package com.ai.assistance.operit.features.orbit

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserTaskScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Guards AI browser calls while a user handles the page: a task's hand-off page, or the browser the
 * user took from Orbit's watch screen. UI callbacks stay usable.
 */
internal object OrbitBrowserControl {
    private val inAiCall = ThreadLocal<Boolean>()

    /** Whether this thread is running an AI browser call (pages it reaches note the AI acted on them). */
    fun isInAiCall(): Boolean = inAiCall.get() == true

    /** How long an AI call waits for another AI's browser action before giving up. */
    private const val QUEUE_WAIT_SECONDS = 90L
    /**
     * How long an AI call waits while the user drives the browser from Orbit's watch screen: a
     * quick step (a code, a tap) is waited for; for longer the AI ends its turn and is woken when
     * the browser comes back, so the user can talk to it meanwhile.
     */
    @Volatile internal var userWaitMs = 2 * 60_000L
        @androidx.annotation.VisibleForTesting set
    /** How long the "the user changed the page" note waits for the AI's next browser call. */
    private const val NOTICE_MS = 10 * 60_000L
    /** Owners that start with this are a user who took the browser from Orbit's watch screen. */
    const val WATCH = "watch:"
    private var owner: String? = null
    private var epoch = 0L
    private var calls = 0
    private var tokenSeed = 0L
    private data class Call(val task: String?, val epoch: Long)
    private val activeCalls = mutableMapOf<Long, Call>()
    private val taskEpochs = mutableMapOf<String, Long>()
    private val waitingCounts = mutableMapOf<String, Int>()
    /**
     * One take-over from the watch screen. Once a call of its task stops waiting for the user, its
     * other calls stop too, even those that see the hand-back first, so none acts on the page the
     * user changed; and handing back wakes the AI after its turn.
     */
    private class Hold { var gaveUp = false }
    private var hold: Hold? = null
    /**
     * Chats to be woken once their turn is over, by the hand-back that asked for it (each has its
     * own number); a browser call that hears the hand-back first takes it.
     */
    private val wakes = mutableMapOf<String, Long>()
    private var wakeSeed = 0L
    private val _waitingForUser = MutableStateFlow<Set<String>>(emptySet())
    /** Tasks whose AI call is held until the user hands the browser back; the status shows it waits for them. */
    val waitingForUser: StateFlow<Set<String>> = _waitingForUser.asStateFlow()

    /** Told once to the next AI call for the same Orbit chat after the user hands the browser back. */
    private class Notice(val talkChatId: String, val text: String, val until: Long)
    private val notices = mutableMapOf<String, Notice>()
    private val invocation = ThreadLocal<Long?>()
    /** Actions in one task are serialized; independent pages can load and act concurrently. */
    private class TaskQueue(val lock: ReentrantLock = ReentrantLock(true), var users: Int = 0)
    private val aiQueues = mutableMapOf<String?, TaskQueue>()
    @Synchronized private fun retainQueue(task: String?): TaskQueue =
        aiQueues.getOrPut(task) { TaskQueue() }.also { it.users++ }
    @Synchronized private fun releaseQueue(task: String?, queue: TaskQueue) {
        // Waiting callers also retain the queue, so a replacement lock cannot overtake them.
        if (--queue.users == 0) aiQueues.remove(task, queue)
    }
    @Synchronized fun isOwner(taskId: String): Boolean = owner == taskId
    @Synchronized fun humanEpoch(taskId: String): Long? = epoch.takeIf { owner == taskId }

    @Synchronized fun acquire(taskId: String) {
        check(owner == null || owner == taskId) { "Another task is waiting for browser input" }
        check(calls == 0) { "The browser is finishing an AI operation. Try opening it again shortly." }
        owner = taskId
        epoch++
    }
    @Synchronized fun release(taskId: String) {
        if (owner == taskId) { owner = null; epoch++ }
    }

    /**
     * The user takes the browser from the watch screen. Unlike [acquire] it does not wait for the
     * AI's current action: new actions wait from now on, and the one in flight is told control changed.
     */
    @Synchronized fun takeOver(id: String): Boolean {
        if (owner != null && owner != id) return false
        if (owner != id) {
            owner = id
            hold = Hold()
            val task = id.removePrefix(WATCH)
            taskEpochs[task] = (taskEpochs[task] ?: 0) + 1
        }
        return true
    }

    /** No AI browser action is running. */
    @Synchronized fun idle(task: String? = null): Boolean =
        if (task == null) calls == 0 else activeCalls.values.none { it.task == task }

    /**
     * Ends [takeOver]. [note] reaches the next AI browser call made for [talkChatId] in the next few
     * minutes instead of its result, so the AI looks at the page again before acting on it.
     * Returns the number of the wake that is to tell the AI once its turn is over (see [takeWake]),
     * or 0 for none: when it [asked] the user, one of its calls stopped waiting for them, or an
     * earlier hand-back still waits to wake it (this one, newer, wakes it instead).
     */
    @Synchronized fun handBack(id: String, talkChatId: String, note: String?, asked: Boolean = false): Long {
        if (owner != id) return if (asked) ++wakeSeed else 0L
        val wakeAfterTurn = hold?.gaveUp == true || asked || talkChatId in wakes
        owner = null
        hold = null
        taskEpochs[talkChatId] = (taskEpochs[talkChatId] ?: 0) + 1
        // Without a note (the AI is not at work and is woken now) an earlier one is told by that wake.
        if (note != null) notices[talkChatId] = Notice(talkChatId, note, System.currentTimeMillis() + NOTICE_MS)
        else notices.remove(talkChatId)
        val wake = if (wakeAfterTurn) ++wakeSeed else 0L
        // A wake for an earlier hand-back is replaced by this one's.
        if (wake != 0L && note != null) wakes[talkChatId] = wake else wakes -= talkChatId
        (this as Object).notifyAll()
        return wake
    }

    /**
     * The AI's turn is over after the hand-back that gave [wake]: true when that wake still has to
     * tell it, once. False when a browser call of that turn already heard the hand-back, or a later
     * hand-back took over the wake.
     */
    @Synchronized fun takeWake(talkChatId: String, wake: Long): Boolean {
        if (wakes[talkChatId] != wake) return false
        wakes -= talkChatId
        notices.remove(talkChatId)
        return true
    }

    /** Whether [wake] still waits for the turn of [talkChatId] to end. */
    @Synchronized fun wakePending(talkChatId: String, wake: Long): Boolean = wakes[talkChatId] == wake

    @Synchronized fun cancelTask(task: String, note: String) {
        if (owner == WATCH + task) { owner = null; hold = null }
        wakes -= task
        taskEpochs[task] = (taskEpochs[task] ?: 0) + 1
        stops[task] = (stops[task] ?: 0) + 1
        notices[task] = Notice(task, note, System.currentTimeMillis() + NOTICE_MS)
        (this as Object).notifyAll()
    }

    /** How many times each task's browser work was stopped ([cancelTask]); a call from before a stop never acts. */
    private val stops = mutableMapOf<String, Long>()
    @Synchronized private fun stopCount(task: String?): Long = task?.let { stops[it] } ?: 0L

    /** Drops the note [cancelTask] left for [task] once no call is left to hear it, so its next call works. */
    @Synchronized fun clearNotice(task: String) {
        if (idle(task)) notices.remove(task)
    }

    /** Retire a finished task only when no action or queued callback can use its pages. */
    fun retire(task: String, block: () -> Unit) {
        val queue = retainQueue(task)
        try {
            if (!queue.lock.tryLock()) return
            try {
                if (idle(task)) {
                    block()
                    synchronized(this) { taskEpochs.remove(task); wakes.remove(task) }
                }
            } finally { queue.lock.unlock() }
        } finally { releaseQueue(task, queue) }
    }

    @Synchronized private fun watching(task: String?): Boolean =
        owner?.startsWith(WATCH) == true && (task == null || owner == WATCH + task)

    /** While the user drives the browser from the watch screen, AI calls wait for it back. */
    @Synchronized private fun awaitUser(task: String?) {
        if (!watching(task)) return
        // Only the task's own take-over is given up on; a call for no Orbit chat just stops.
        val mine = hold.takeIf { task != null && owner == WATCH + task }
        val until = System.currentTimeMillis() + userWaitMs
        task?.let { waitingCounts[it] = (waitingCounts[it] ?: 0) + 1; _waitingForUser.value = waitingCounts.keys.toSet() }
        try {
            // A new take-over (handed back and taken again meanwhile) is waited for afresh by the caller.
            while (watching(task) && (mine == null || hold === mine)) {
                // Another call of this task already stopped waiting: this one stops too.
                if (mine?.gaveUp == true) throw IllegalStateException(stillUsing(wakes = true))
                val left = until - System.currentTimeMillis()
                if (left <= 0) {
                    if (mine != null) {
                        mine.gaveUp = true
                        (this as Object).notifyAll()
                    }
                    throw IllegalStateException(stillUsing(wakes = mine != null))
                }
                (this as Object).wait(left)
            }
            // Handed back after the take-over was given up on: the AI was told to stop, and is
            // woken to look at the page again.
            if (mine?.gaveUp == true) throw IllegalStateException(stillUsing(wakes = true))
        } finally {
            task?.let {
                val left = (waitingCounts[it] ?: 1) - 1
                if (left > 0) waitingCounts[it] = left else waitingCounts.remove(it)
                _waitingForUser.value = waitingCounts.keys.toSet()
            }
        }
    }

    /** Only a task's AI is woken when the browser comes back; any other is told to try again later. */
    private fun stillUsing(wakes: Boolean) = if (wakes) {
        "The user is still using the browser. Stop browsing and end your turn now: tell them you will go on " +
            "when they hand it back. You will be told when they do."
    } else {
        "The user is still using the browser. Stop browsing for now and ask them to tell you once they hand it back, " +
            "so you can continue."
    }

    @Synchronized fun beginAi(talkChatId: String? = null): Long {
        check(owner == null || (owner!!.startsWith(WATCH) && !watching(talkChatId))) {
            "The browser is being controlled by the user. Try again after they finish."
        }
        notices.entries.removeAll { System.currentTimeMillis() > it.value.until }
        notices.remove(talkChatId)?.let {
            // This turn hears the hand-back now; it is not woken for it again afterwards.
            talkChatId?.let(wakes::remove)
            throw IllegalStateException(it.text)
        }
        calls++
        val token = ++tokenSeed
        activeCalls[token] = Call(talkChatId, epoch + (talkChatId?.let(taskEpochs::get) ?: 0))
        return token
    }
    @Synchronized private fun endAi(token: Long) { activeCalls.remove(token); calls-- }
    @Synchronized fun check(token: Long?) {
        if (token == null) return
        val call = activeCalls[token]
        check(call != null && !watching(call.task) &&
            (owner == null || owner!!.startsWith(WATCH)) &&
            call.epoch == epoch + (call.task?.let(taskEpochs::get) ?: 0)) {
            "Browser control changed; this action was cancelled"
        }
    }
    fun token(): Long? = invocation.get()
    /** [callerChatId] is the chat the call comes from when the tool runtime does not carry it (package calls). */
    fun <T> aiCall(callerChatId: String? = null, block: () -> T): T {
        val caller = OrbitBrowserWatch.caller(callerChatId)
        return callForTask(caller?.executorChatId, { OrbitBrowserWatch.begin(caller) },
            { OrbitBrowserWatch.end(caller) }) {
            val outer = inAiCall.get()
            inAiCall.set(true)
            try {
                block()
            } finally {
                inAiCall.set(outer)
            }
        }
    }

    /** Kept separate from caller discovery so isolation can be tested without Android. */
    internal fun <T> callForTask(task: String?, begin: () -> Unit = {}, end: () -> Unit = {}, block: () -> T): T {
        // Counted before any wait: a call still waiting (for the user, or its turn) when the work is stopped ends instead.
        val stopsBefore = stopCount(task)
        val queue = retainQueue(task)
        val aiQueue = queue.lock
        try {
            while (true) {
                awaitUser(task)
                if (!aiQueue.tryLock(QUEUE_WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw IllegalStateException(
                        "The browser is busy with another action in this task. Try again in a moment."
                    )
                }
                // The user took the browser while this call queued: give the queue back and wait for them.
                if (!watching(task)) break
                aiQueue.unlock()
            }
            try {
                val old = invocation.get()
                val token = synchronized(this) {
                    if (stopCount(task) != stopsBefore) {
                        // It hears the stop's own note, which is then used up.
                        val note = task?.let { notices.remove(it)?.text }
                        throw IllegalStateException(note ?: "This browser work was stopped; the action was cancelled.")
                    }
                    beginAi(task)
                }
                invocation.set(token)
                return try {
                    BrowserTaskScope.withScope(task) {
                        begin()
                        try { block().also { check(token) } } finally { end() }
                    }
                } finally {
                    invocation.set(old)
                    endAi(token)
                }
            } finally { aiQueue.unlock() }
        } finally { releaseQueue(task, queue) }
    }
}

package com.ai.assistance.operit.core.tools.phone

import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A log line; logging never gets in the way of acting. */
internal fun phoneActLog(message: String) {
    runCatching { com.ai.assistance.operit.util.AppLogger.d("PhoneActStream", message) }
}

/** Thrown right before an input when the actions were cut meanwhile: that input is not sent. */
internal class PhoneActionsCut(reason: String) : IllegalStateException(reason)

/**
 * The actions of one act call: all known up front, or still arriving while the model writes them.
 * Cutting it stops the call: an input already on its way finishes, no further input is sent.
 */
class PhoneActionRows private constructor(val streamed: Boolean) {
    private val lock = Any()
    private val rows = mutableListOf<Map<String, String>>()
    private var closed = false
    private var cut: String? = null
    private val changes = MutableStateFlow(0L)
    @Volatile private var inbox: com.ai.assistance.operit.core.chat.TurnInputInbox? = null

    /** The call's complete arguments once it is fully written; null while not (or never) complete. */
    @Volatile var finalArgs: Map<String, String>? = null
        private set

    val size: Int get() = synchronized(lock) { rows.size }
    val cutReason: String? get() = synchronized(lock) { cut }
    val isClosed: Boolean get() = synchronized(lock) { closed }

    fun snapshot(): List<Map<String, String>> = synchronized(lock) { rows.toList() }

    fun add(row: Map<String, String>): Boolean = synchronized(lock) {
        if (closed || rows.size >= PhoneControlBatch.MAX_ACTIONS) return false
        rows.add(row)
        changes.value++
        true
    }

    /** No more actions come; [args] are the call's complete arguments, or null when it never completed. */
    fun close(args: Map<String, String>?) = synchronized(lock) {
        if (args != null && finalArgs == null) finalArgs = args
        closed = true
        changes.value++
    }

    fun cut(reason: String) = synchronized(lock) {
        if (cut == null) cut = reason
        changes.value++
    }

    /** A message from the user in [inbox] cuts these actions too. */
    fun watch(inbox: com.ai.assistance.operit.core.chat.TurnInputInbox?) {
        if (inbox != null) this.inbox = inbox
    }

    /** Called right before each input: throws [PhoneActionsCut] once cut, or once the user wrote meanwhile. */
    fun requireGoing() {
        if (inbox?.hasPendingUserInput() == true) cut(PhoneActStreams.USER_MESSAGE)
        cutReason?.let { throw PhoneActionsCut(it) }
    }

    /** Action [index] once it is there; null when there are no more (then see [cutReason]). */
    suspend fun await(index: Int): Map<String, String>? {
        changes.first { synchronized(lock) { cut != null || index < rows.size || closed } }
        return synchronized(lock) { if (cut != null) null else rows.getOrNull(index) }
    }

    companion object {
        fun of(rows: List<Map<String, String>>): PhoneActionRows =
            PhoneActionRows(streamed = false).apply {
                synchronized(lock) { this.rows.addAll(rows) }
                close(null)
            }

        fun streaming(): PhoneActionRows = PhoneActionRows(streamed = true)
    }
}

/** Reads as much of a JSON text as has been written so far; a value still being written is left out. */
internal object PartialJson {
    class Obj {
        val fields = LinkedHashMap<String, Any?>()
        var closed = false
    }

    class Arr {
        val items = ArrayList<Any?>()
        var closed = false
    }

    /** A complete number, true, false or null, as written. */
    data class Raw(val text: String)

    /** Throws [IllegalArgumentException] when the text is not JSON. */
    fun parse(text: String): Any? = Parser(text).value()

    private class Parser(private val s: String) {
        private var i = 0
        var eof = false
            private set

        private fun skip() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun atEnd(): Boolean {
            skip()
            if (i >= s.length) eof = true
            return eof
        }

        fun value(): Any? {
            if (atEnd()) return null
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                else -> raw()
            }
        }

        private fun obj(): Obj {
            val o = Obj()
            i++
            while (true) {
                if (atEnd()) return o
                when (s[i]) {
                    '}' -> { i++; o.closed = true; return o }
                    ',' -> { i++; continue }
                    '"' -> {}
                    else -> throw IllegalArgumentException("Bad object at $i")
                }
                val key = str() ?: return o
                if (atEnd()) return o
                require(s[i] == ':') { "Missing colon at $i" }
                i++
                val v = value()
                if (eof) {
                    if (v is Obj || v is Arr) o.fields[key] = v
                    return o
                }
                o.fields[key] = v
            }
        }

        private fun arr(): Arr {
            val a = Arr()
            i++
            while (true) {
                if (atEnd()) return a
                when (s[i]) {
                    ']' -> { i++; a.closed = true; return a }
                    ',' -> { i++; continue }
                }
                val v = value()
                if (eof) {
                    if (v is Obj || v is Arr) a.items.add(v)
                    return a
                }
                a.items.add(v)
            }
        }

        private fun str(): String? {
            i++
            val out = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) break
                        when (val e = s[i++]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            'r' -> out.append('\r')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'u' -> {
                                if (i + 4 > s.length) { i = s.length; break }
                                out.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
            eof = true
            return null
        }

        private fun raw(): Raw? {
            val start = i
            while (i < s.length && s[i] !in ",}] \n\r\t") i++
            // A number may go on in the next chunk.
            if (i >= s.length) { eof = true; return null }
            val text = s.substring(start, i)
            require(text.isNotEmpty()) { "Bad value at $start" }
            return Raw(text)
        }
    }
}

/**
 * Acts started while the model was still writing their call, by observation_id. When the finished
 * call is then run as usual, it joins its act instead of acting again.
 */
internal object PhoneActStreams {
    class Entry(val observationId: String, val turn: String?, val chat: String?, val session: String, val rows: PhoneActionRows) {
        val result = CompletableDeferred<ToolResult>()
        val claimed = AtomicBoolean(false)
        /** The run acting on [rows]. */
        @Volatile var job: Job? = null
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    /** Runs streamed acts; tied to no request, since an act outlives the request that wrote it. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val CHANGED = "The call changed while it was being written, so the actions after the ones already sent were not sent. Observe again."
    const val UNREADABLE = "The rest of the call could not be read, so the actions after the ones already sent were not sent. Observe again."
    const val ABANDONED = "The call was never completed, so only the actions written by then were sent. Observe again."
    const val USER_MESSAGE = "The user sent a new message, so the remaining actions were not sent. Read it first; observe again before acting."
    const val STOPPED = "Phone control was stopped, so the remaining actions were not sent. An attempted input may have taken effect; observe before acting."

    /** What a run that never acted reports: the call would no longer run unasked, so the finished call goes the usual way. */
    val DECLINED = ToolResult(toolName = "phone_control:act", success = false, result = StringResultData(""), error = "declined")

    /** Registers an act for [observationId]; null when one already started for it (a resent call never acts twice). */
    fun begin(observationId: String, turn: String?, chat: String?, session: String, rows: PhoneActionRows): Entry? {
        val entry = Entry(observationId, turn, chat, session, rows)
        if (entries.putIfAbsent(observationId, entry) != null) return null
        entry.result.invokeOnCompletion {
            // Kept until the finished call collects it; an act nobody collects goes after a while.
            scope.launch {
                delay(120_000)
                entries.remove(observationId, entry)
            }
        }
        return entry
    }

    /**
     * The result of the act already running for this complete call, made in chat [chat] during turn
     * [turn]; null when none is (or it declined). Only the call that started it may join it.
     */
    suspend fun claim(args: Map<String, String>, turn: String?, chat: String?): ToolResult? {
        val id = args["observation_id"] ?: return null
        val entry = entries[id] ?: return null
        if (entry.turn != turn || entry.chat != chat || entry.session != args["session_id"]) return null
        if (!entry.claimed.compareAndSet(false, true)) {
            return ToolResult(toolName = "phone_control:act", success = false, result = StringResultData(""),
                error = "These actions already ran for observation_id=$id. Do not repeat them; observe again.")
        }
        val final = runCatching { PhoneControlBatch.actions(args) }.getOrNull()
        val sent = entry.rows.snapshot()
        phoneActLog(
            "call finished: ${sent.size} action(s) arrived while written, ${final?.size ?: "?"} in total")
        when {
            final == null -> entry.rows.cut(UNREADABLE)
            final.size < sent.size || final.subList(0, sent.size) != sent -> entry.rows.cut(CHANGED)
            else -> final.drop(sent.size).forEach { entry.rows.add(it) }
        }
        entry.rows.close(args)
        return try {
            entry.result.await().takeUnless { it === DECLINED }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // Whoever waited is gone (the turn was stopped): so is the act.
            stop(entry, STOPPED)
            throw cancelled
        } finally {
            entries.remove(id, entry)
        }
    }

    /** The act's call will not come (or comes cut short): no further input is sent. */
    fun abandon(entry: Entry, reason: String) {
        entry.rows.cut(reason)
        entry.rows.close(null)
    }

    /** Ends the act now, also an input it is still preparing. */
    fun stop(entry: Entry, reason: String) {
        abandon(entry, reason)
        entry.job?.cancel()
    }

    /** The turn is over: acts whose call never arrived stop. */
    fun finishTurn(turn: String) {
        entries.values.filter { it.turn == turn }.forEach { abandon(it, ABANDONED) }
    }
}

/**
 * Lets a phone_control:act call act while the model is still writing it: each action is sent as
 * soon as it is complete, checked against the screen first like any other. Installed by the host
 * around one model request, only when the call would run at once anyway (no prompt or review), and
 * only for the reply's first tool call, so no other call runs out of order.
 */
internal class PhoneActTap(
    private val turn: String?,
    /** The chat whose model writes the call. */
    private val chat: String?,
    /** Whether a direct call and a call through package_proxy run unasked. */
    private val directAllowed: Boolean,
    private val proxyAllowed: Boolean,
    /**
     * Starts the act with [args] (all but the actions) reading its actions from [rows]. The run checks
     * again that the call still runs unasked before it sends anything, else completes [done] with
     * [PhoneActStreams.DECLINED].
     */
    private val launch: (args: Map<String, String>, rows: PhoneActionRows, done: CompletableDeferred<ToolResult>, viaProxy: Boolean) -> Job,
    private val cancelWith: Job?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PhoneActTap> {
        private const val MAX_ARGUMENT_CHARS = 64 * 1024
        private const val ACT = "phone_control:act"
        private const val PROXY = "package_proxy"
        private val number = Regex("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?")
    }

    private val lock = Any()
    private var firstIndex: Int? = null
    private var ignored = false
    private var entry: PhoneActStreams.Entry? = null
    private var fed = 0
    private var session: String? = null
    private var observation: String? = null

    /**
     * Called by a provider when tool call [index] starts (with no arguments yet) and each time more
     * of its arguments has arrived. A provider retry writes the call again from the start.
     */
    fun onArguments(index: Int, name: String, arguments: () -> String) = synchronized(lock) {
        if (firstIndex == null) firstIndex = index
        if (index != firstIndex || ignored) return@synchronized
        if (name.isEmpty()) return@synchronized
        val viaProxy = when (name) {
            ACT -> false
            PROXY -> true
            else -> { stopFeeding(); return@synchronized }
        }
        if (!(if (viaProxy) proxyAllowed else directAllowed)) { stopFeeding(); return@synchronized }
        val text = arguments()
        if (text.length > MAX_ARGUMENT_CHARS) { stopFeeding(); return@synchronized }
        try {
            feed(viaProxy, text)
        } catch (e: IllegalArgumentException) {
            // Not readable as it comes; the finished call goes the usual way (or is cut short if it acted).
            stopFeeding()
        }
    }

    /** Nothing more is streamed; an act already started keeps only the actions it has. */
    private fun stopFeeding() {
        ignored = true
        entry?.rows?.cut(PhoneActStreams.CHANGED)
    }

    private fun feed(viaProxy: Boolean, text: String) {
        val root = PartialJson.parse(text) as? PartialJson.Obj ?: return
        val args = if (viaProxy) {
            val target = root.fields["tool_name"]
            if (target == null) {
                if (root.closed) stopFeeding()
                return
            }
            if (target != ACT) { stopFeeding(); return }
            when (val params = root.fields["params"]) {
                null -> return
                is PartialJson.Obj -> params
                else -> { stopFeeding(); return }
            }
        } else root
        if ("action" in args.fields) { stopFeeding(); return }
        val actions = when (val value = args.fields["actions"]) {
            null -> return
            is PartialJson.Arr -> value
            else -> { stopFeeding(); return }
        }
        val rows = mutableListOf<Map<String, String>>()
        for (item in actions.items) {
            if (item !is PartialJson.Obj) { stopFeeding(); return }
            if (!item.closed) break
            rows += item.fields.mapValues { (_, value) ->
                when {
                    value is String -> value
                    value is PartialJson.Raw && number.matches(value.text) -> value.text
                    // The usual call reports it; nothing more is streamed.
                    else -> { stopFeeding(); return }
                }
            }
        }
        val running = entry
        if (running == null) {
            if (rows.isEmpty()) return
            val session = args.fields["session_id"] as? String ?: return
            val observation = args.fields["observation_id"] as? String ?: return
            val scalars = args.fields.filterKeys { it != "actions" }.mapNotNull { (key, value) ->
                when (value) {
                    is String -> key to value
                    is PartialJson.Raw -> key to value.text
                    else -> null
                }
            }.toMap() + ("session_id" to session) + ("observation_id" to observation)
            val queue = PhoneActionRows.streaming()
            val started = PhoneActStreams.begin(observation, turn, chat, session, queue) ?: run { ignored = true; return }
            rows.forEach { queue.add(it) }
            fed = rows.size
            this.session = session
            this.observation = observation
            entry = started
            val job = launch(scalars, queue, started.result, viaProxy)
            started.job = job
            // Also when the run was cancelled before it began.
            job.invokeOnCompletion {
                started.result.complete(ToolResult(toolName = ACT, success = false, result = StringResultData(""),
                    error = PhoneActStreams.STOPPED))
            }
            // Stopping the turn stops the act at once, not after the turn has wound down.
            @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
            val watch = cancelWith?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
                if (cause != null) PhoneActStreams.stop(started, PhoneActStreams.STOPPED)
            }
            job.invokeOnCompletion { watch?.dispose() }
            phoneActLog(
                "act started while still being written, ${rows.size} action(s) so far")
            return
        }
        // A retried request writes the call anew: it must be the same call as far as it was sent,
        // and nothing more goes to the act until it says, again, which screen it is for.
        val writtenSession = args.fields["session_id"]
        val writtenObservation = args.fields["observation_id"]
        if ((writtenSession != null && writtenSession != session) ||
            (writtenObservation != null && writtenObservation != observation)) {
            stopFeeding()
            return
        }
        val sent = running.rows.snapshot()
        if ((0 until minOf(rows.size, fed)).any { rows[it] != sent.getOrNull(it) }) {
            stopFeeding()
            return
        }
        if (writtenSession == null || writtenObservation == null) return
        while (fed < rows.size) running.rows.add(rows[fed++])
    }

    /** The model request is over; [cutReason] when its act must not go on (the user wrote, or it failed). */
    fun finish(cutReason: String?) {
        val running = synchronized(lock) { entry } ?: return
        if (cutReason != null) PhoneActStreams.abandon(running, cutReason)
    }
}

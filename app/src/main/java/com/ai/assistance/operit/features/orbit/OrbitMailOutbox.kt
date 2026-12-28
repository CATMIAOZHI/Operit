package com.ai.assistance.operit.features.orbit

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Mail the user wrote on the mail page, from the first word until it is out: drafts kept on this
 * phone and mail being sent. A send waits [OrbitMailStore.UNDO_MS] so it can be taken back, then for
 * a network, and is then tried exactly once. What did not go out stays here for the user to send again;
 * when a broken connection leaves it unknown, it says so and never sends a second time by itself.
 */
internal class OrbitMailOutbox private constructor(private val context: Context, private val orbitId: String) {
    enum class State { DRAFT, WAITING, SENDING, FAILED, UNKNOWN }

    /** A file of another mail that still has to be fetched for this one (forwarding, or going on with a draft). */
    data class Bring(val box: String, val mail: String, val index: Int, val name: String, val type: String, val size: Long)

    data class Entry(
        val id: String, val state: State, val box: String,
        /** As typed; checked when it is sent. */
        val to: String, val cc: String, val bcc: String, val subject: String, val body: String,
        /** The original under a reply or forward. */
        val quote: String? = null,
        val inReplyTo: String? = null, val references: String? = null, val answerId: String? = null,
        /** The mailbox's own draft this was opened from; it goes once this is sent. */
        val replaces: String? = null,
        val files: List<OrbitMailFile> = emptyList(),
        /** Files this mail should carry but does not have yet; it is not sent without them. */
        val bring: List<Bring> = emptyList(),
        /** Why it did not go out: a text of the app, and the server's own words when it gave any. */
        val problem: Int? = null, val answer: String = "",
        val changedAt: Long = System.currentTimeMillis(),
        /** The alias of [box] it goes out from; null for the mailbox's own address. */
        val from: String? = null,
    ) {
        val blank: Boolean get() = to.isBlank() && cc.isBlank() && bcc.isBlank() && body.isBlank() && files.isEmpty() && bring.isEmpty() &&
            (subject.isBlank() || quote != null)

        fun composed(): OrbitMailBox.Composed = OrbitMailBox.Composed(
            typed(to), typed(cc), typed(bcc), subject, body,
            quote, inReplyTo, references, answerId, files, from)
    }

    private val _entries = MutableStateFlow<List<Entry>?>(null)
    /** Everything here, newest first; null until read. */
    val entries: StateFlow<List<Entry>?> = _entries.asStateFlow()
    private val _sent = MutableStateFlow(0)
    /** Counts mail that went out while the app runs. */
    val sent: StateFlow<Int> = _sent.asStateFlow()
    private val lock = Mutex()
    @Volatile private var dropped = false

    private fun file() = OrbitSecretFile.forOrbit(context, orbitId, STORE, MAX_BYTES)
    private fun folder(id: String) = File(root(context, orbitId), id)

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) { lock.withLock { read(); block() } }

    private fun read() {
        if (_entries.value != null) return
        val array = file().read()?.let { JSONObject(it).optJSONArray("mails") } ?: JSONArray()
        _entries.value = (0 until array.length()).map { parse(array.getJSONObject(it)) }.map {
            // The app went away in the middle of sending: only the mailbox knows whether it went out.
            if (it.state == State.SENDING) it.copy(state = State.UNKNOWN, problem = R.string.orbit_mail_send_unknown) else it
        }
    }

    private fun write(entries: List<Entry>) {
        check(!dropped) { "This Orbit is being deleted" }
        if (entries.isEmpty()) file().delete()
        else file().write(JSONObject().put("mails", JSONArray().apply { entries.forEach { put(json(it)) } }).toString())
        _entries.value = entries
    }

    /** Reads the list, and makes sure mail still waiting has its work: the app may have gone away before it was set up. */
    suspend fun load() {
        locked { _entries.value.orEmpty().filter { it.state == State.WAITING } }.forEach {
            val left = it.changedAt + OrbitMailStore.UNDO_MS - System.currentTimeMillis()
            schedule(it.id, left.coerceIn(0L, OrbitMailStore.UNDO_MS), ExistingWorkPolicy.KEEP)
        }
    }

    /** The mail as it stands, what was typed a moment ago included. */
    suspend fun get(id: String): Entry? = writing[id] ?: locked { _entries.value.orEmpty().firstOrNull { it.id == id } }

    // ---- while it is being written ----

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Mails open in the editor, as typed; kept on the phone a moment after each change. */
    private val writing = ConcurrentHashMap<String, Entry>()
    private val keeping = ConcurrentHashMap<String, Job>()
    /** Those of [writing] the user changed. */
    private val changed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _unkept = MutableStateFlow<Set<String>>(emptySet())
    /** Mails being written that could not be kept on the phone (no space, too many drafts). */
    val unkept: StateFlow<Set<String>> = _unkept.asStateFlow()

    /** Runs [block] to its end even when the page that asked for it closes. */
    private suspend fun <T> toTheEnd(block: suspend () -> T): T = scope.async { block() }.await()

    /** Opens [entry] for writing. Nothing is kept of it until something is changed. */
    fun begin(entry: Entry) { writing[entry.id] = entry }

    /** [entry] as it is now, after a change by the user. */
    fun edit(entry: Entry) {
        writing[entry.id] = entry
        changed += entry.id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(KEEP_AFTER_MS)
            writing[entry.id]?.let { tryKeep(it) }
        }
        keeping.put(entry.id, job)?.cancel()
        job.start()
    }

    /** [keep], or null when the phone could not. */
    private suspend fun tryKeep(entry: Entry): Boolean? = try {
        keep(entry).also { _unkept.update { it - entry.id } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not keep a draft: ${e.javaClass.simpleName}")
        _unkept.update { it + entry.id }
        null
    }

    /** What became of a mail whose editor closed. */
    enum class Left { KEPT, NOTHING, FAILED }

    /**
     * The editor closed: what was changed is kept as a draft now, and a mail nothing was changed on goes
     * away. When it cannot be kept it stays here as it is, for the editor to open again.
     */
    suspend fun leave(id: String): Left = toTheEnd {
        keeping.remove(id)?.cancel()
        val entry = writing[id]
        if (entry != null && id in changed) {
            val kept = tryKeep(entry) ?: return@toTheEnd Left.FAILED
            // Opened and changed again meanwhile: that editor goes on with it.
            if (writing.remove(id, entry)) changed -= id
            return@toTheEnd if (kept) Left.KEPT else Left.NOTHING
        }
        writing.remove(id)
        // Files fetched for a mail that was never kept.
        try {
            locked { if (_entries.value.orEmpty().none { it.id == id } && !writing.containsKey(id)) folder(id).deleteRecursively() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Whether anything needs them cannot be told while the list cannot be read: they stay.
            AppLogger.w(TAG, "Could not clear a mail's files: ${e.javaClass.simpleName}")
        }
        Left.NOTHING
    }

    /** Sent or thrown away: nothing typed before may bring it back. */
    private fun stopWriting(id: String) {
        writing.remove(id)
        changed -= id
        _unkept.update { it - id }
        keeping.remove(id)?.cancel()
    }

    /** Keeps [entry] as a draft; an empty one goes away instead. Mail already on its way is left alone. */
    suspend fun keep(entry: Entry): Boolean = locked {
        val all = _entries.value.orEmpty()
        val old = all.firstOrNull { it.id == entry.id }
        if (old != null && (old.state == State.WAITING || old.state == State.SENDING)) return@locked false
        if (entry.blank) {
            if (old != null) { write(all - old); folder(entry.id).deleteRecursively() }
            return@locked false
        }
        check(old != null || all.size < MAX_ENTRIES) { "Too many drafts" }
        // Editing a mail whose fate is unknown keeps saying so until it is sent anew; a refused sender is settled by another one.
        val state = if (old != null && (old.state == State.UNKNOWN || old.state == State.FAILED && !senderFixed(old, entry))) old.state else State.DRAFT
        write(listOf(entry.copy(state = state, problem = old?.problem.takeIf { state != State.DRAFT },
            answer = if (state != State.DRAFT) old?.answer.orEmpty() else "", changedAt = System.currentTimeMillis())) + all.filter { it.id != entry.id })
        true
    }

    /** Throws a mail away, files and all. One that is going out this moment is left alone. */
    suspend fun delete(id: String): Unit = toTheEnd {
        stopWriting(id)
        val gone = locked {
            val all = _entries.value.orEmpty()
            if (all.any { it.id == id && it.state == State.SENDING }) return@locked false
            write(all.filter { it.id != id })
            folder(id).deleteRecursively()
            true
        }
        if (gone) {
            WorkManager.getInstance(context).cancelUniqueWork(work(id))
            // There is room again for one that could not be kept.
            _unkept.value.forEach { other -> writing[other]?.let { tryKeep(it) } }
        }
    }

    /** Sends [entry] once the time to take it back is over. Throws with what to fix when it cannot be sent as it is. */
    suspend fun send(entry: Entry) {
        OrbitMailBox.checkRecipients(entry.composed(), needsRecipient = true)
        require(entry.files.sumOf { it.file.length() } <= OrbitMailBox.MAX_FILES_BYTES) { "The files are too large" }
        require(entry.bring.isEmpty()) { "Some files are not here yet" }
        toTheEnd {
            stopWriting(entry.id)
            locked {
                val all = _entries.value.orEmpty()
                check(all.none { it.id == entry.id && (it.state == State.WAITING || it.state == State.SENDING) }) { "Already on its way" }
                write(listOf(entry.copy(state = State.WAITING, problem = null, answer = "", changedAt = System.currentTimeMillis())) +
                    all.filter { it.id != entry.id })
            }
            schedule(entry.id, OrbitMailStore.UNDO_MS)
        }
    }

    private fun schedule(id: String, delayMs: Long, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        val request = OneTimeWorkRequestBuilder<OrbitMailSendWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .setInputData(workDataOf(KEY_ORBIT to orbitId, KEY_MAIL to id)).build()
        WorkManager.getInstance(context).enqueueUniqueWork(work(id), policy, request)
    }

    /** Takes a waiting mail back as a draft; null when it is already going out. */
    suspend fun takeBack(id: String): Entry? = toTheEnd {
        val entry = locked {
            val all = _entries.value.orEmpty()
            val old = all.firstOrNull { it.id == id && it.state == State.WAITING } ?: return@locked null
            val draft = old.copy(state = State.DRAFT)
            write(all.map { if (it.id == id) draft else it })
            draft
        }
        if (entry != null) WorkManager.getInstance(context).cancelUniqueWork(work(id))
        entry
    }

    /** Sends the waiting mail [id], once. Called by [OrbitMailSendWorker] only. */
    suspend fun deliver(id: String) {
        // Not broken off half way when the system stops this run: from here on it is settled below in any case.
        val entry = withContext(NonCancellable) { locked {
            val all = _entries.value.orEmpty()
            val waiting = all.firstOrNull { it.id == id && it.state == State.WAITING } ?: return@locked null
            val going = waiting.copy(state = State.SENDING)
            // Written before anything leaves: a crash from here on never leads to a second send.
            write(all.map { if (it.id == id) going else it })
            going
        } } ?: return
        val sending = OrbitMailSending()
        val outcome = try {
            currentCoroutineContext().ensureActive()
            val box = OrbitMailClient.boxes(context, orbitId).firstOrNull { it.id == entry.box }
            if (box == null) Outcome(State.FAILED, R.string.orbit_mail_send_no_box)
            else if (!box.sendsFrom(entry.from)) Outcome(State.FAILED, R.string.orbit_mail_send_no_alias)
            // Never without a file the user put on it.
            else if (entry.files.any { !it.file.isFile }) Outcome(State.FAILED, R.string.orbit_mail_send_no_file)
            else {
                OrbitMailClient.send(context, orbitId, box, entry.composed(), sending)
                Outcome(null)
            }
        } catch (e: Throwable) {
            val cancelled = e is CancellationException
            AppLogger.w(TAG, "Sending stopped: ${e.javaClass.simpleName}")
            val after = outcome(sending, cancelled, e)
            // The system stopped this run (the network went away): the next one may still send it.
            withContext(NonCancellable) { settle(entry, after) }
            if (cancelled) throw e
            if (e !is Exception) throw e
            return
        }
        withContext(NonCancellable) { settle(entry, outcome) }
    }

    private suspend fun settle(entry: Entry, outcome: Outcome) {
        locked {
            val all = _entries.value.orEmpty()
            val now = if (outcome.state == null) all.filter { it.id != entry.id } else all.map {
                if (it.id == entry.id) it.copy(state = outcome.state, problem = outcome.problem, answer = outcome.answer) else it
            }
            try {
                write(now)
            } catch (e: Exception) {
                // The phone could not keep it. Shown right for now; read again later it counts as unknown, never as waiting.
                AppLogger.w(TAG, "Could not keep what became of a mail: ${e.javaClass.simpleName}")
                _entries.value = now
            }
            if (outcome.state == null) folder(entry.id).deleteRecursively()
        }
        if (outcome.state == null) {
            _sent.value++
            // The draft it was written from is no longer needed; a leftover one does no harm.
            entry.replaces?.let { old ->
                runCatching {
                    val box = OrbitMailClient.boxes(context, orbitId).firstOrNull { it.id == entry.box } ?: return@runCatching
                    OrbitMailClient.move(context, orbitId, box, listOf(old), OrbitMailRoles.TRASH)
                }
            }
        } else if (outcome.state != State.WAITING) OrbitMailWatch.tellUnsent(context, orbitId, entry, outcome.state == State.UNKNOWN)
    }

    /** What became of a send; [state] null: it is out. */
    internal class Outcome(val state: State?, val problem: Int? = null, val answer: String = "")

    /** A new empty mail's folder for files, made when the first is added. */
    fun newFile(entryId: String, name: String): File {
        val clean = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120).trim('.', ' ').ifEmpty { "file" }
        val dir = File(folder(entryId), UUID.randomUUID().toString().take(8))
        check(dir.mkdirs()) { "Could not make a folder for the file" }
        return File(dir, clean)
    }

    /** Fetches [bring] for the mail [entryId]. */
    suspend fun fetch(entryId: String, bring: Bring): OrbitMailFile {
        val box = OrbitMailClient.boxes(context, orbitId).firstOrNull { it.id == bring.box } ?: throw IllegalStateException("The mailbox is not connected")
        val file = OrbitMailClient.attachment(context, orbitId, box, bring.mail, bring.index, folder(entryId))
        return OrbitMailFile(bring.name, bring.type, file)
    }

    /** Adds or removes [alias] as an address the mailbox [box] can send from. */
    suspend fun setAlias(box: String, alias: String, there: Boolean) = OrbitMailAccounts.setAlias(context, orbitId, box, alias, there)

    companion object {
        private const val TAG = "OrbitMailOutbox"
        private const val STORE = "mailoutbox"
        private const val MAX_BYTES = 12_000_000
        private const val MAX_ENTRIES = 200
        private const val KEEP_AFTER_MS = 1_200L
        const val MAX_BODY = 100_000
        internal const val KEY_ORBIT = "orbit"
        internal const val KEY_MAIL = "mail"

        private val outboxes = ConcurrentHashMap<String, OrbitMailOutbox>()

        fun of(context: Context, orbitId: String): OrbitMailOutbox =
            outboxes.getOrPut(orbitId) { OrbitMailOutbox(context.applicationContext, orbitId) }

        private fun work(id: String) = "orbit-mail-send-$id"
        private fun root(context: Context, orbitId: String) = File(context.noBackupFilesDir, "mail-outbox/$orbitId")

        /** The app started: mail sent just before it went away still goes out, without the mail page. */
        suspend fun resume(context: Context) {
            OrbitPreferences.getInstance(context).current().orbits.filter { !it.deleting }.forEach { orbit ->
                val outbox = of(context, orbit.id)
                if (outbox.file().exists()) outbox.load()
            }
        }

        /** Addresses as people type them: commas of a Chinese keyboard, and one left at the end. */
        internal fun typed(text: String): List<String> =
            OrbitMailBox.addressList(text.replace(Regex("[，；、;\\n]"), ",").trim().trim(',').trim())

        /** The Orbit is being deleted: nothing more goes out. Its list goes with its other stores. */
        suspend fun forget(context: Context, orbitId: String) = withContext(Dispatchers.IO) {
            val outbox = of(context, orbitId)
            outbox.lock.withLock {
                runCatching { outbox.read() }
                outbox.dropped = true
                outbox.scope.coroutineContext[Job]?.cancel()
                outbox._entries.value.orEmpty().forEach { WorkManager.getInstance(context).cancelUniqueWork(work(it.id)) }
            }
            root(context, orbitId).deleteRecursively()
            outboxes.remove(orbitId)
            Unit
        }

        /**
         * What to say about a send that stopped with [e]. Accepted: it is out, whatever came after.
         * Not handed over: it certainly is not. In between only the mailbox knows.
         */
        internal fun outcome(sending: OrbitMailSending, cancelled: Boolean, e: Throwable): Outcome = when {
            sending.accepted -> Outcome(null)
            sending.handedOver -> Outcome(State.UNKNOWN, R.string.orbit_mail_send_unknown)
            cancelled -> Outcome(State.WAITING)
            e is OrbitMailRefused -> Outcome(State.FAILED, R.string.orbit_mail_send_refused, e.message.orEmpty())
            else -> Outcome(State.FAILED, OrbitMailClient.problem(e))
        }

        /** Why a mail did not go out that another sender puts right. */
        private val SENDER_PROBLEMS = setOf(R.string.orbit_mail_send_no_box, R.string.orbit_mail_send_no_alias, R.string.orbit_mail_send_from_refused)

        /** Whether [old] did not go out because of its sender, and [now] has another one. */
        internal fun senderFixed(old: Entry, now: Entry): Boolean =
            old.state == State.FAILED && old.problem in SENDER_PROBLEMS && (old.box != now.box || old.from != now.from)

        private fun json(e: Entry) = JSONObject().put("id", e.id).put("state", e.state.name).put("box", e.box)
            .put("to", e.to).put("cc", e.cc).put("bcc", e.bcc).put("subject", e.subject).put("body", e.body)
            .putOpt("quote", e.quote).putOpt("in_reply_to", e.inReplyTo).putOpt("references", e.references)
            .putOpt("answer_id", e.answerId).putOpt("replaces", e.replaces).put("answer", e.answer).put("changed_at", e.changedAt)
            .putOpt("from", e.from)
            // Texts are kept by name: their numbers change with every build.
            .putOpt("problem", e.problem?.let(PROBLEMS::get))
            .put("files", JSONArray().apply {
                e.files.forEach { put(JSONObject().put("name", it.name).put("type", it.type).put("path", it.file.path)) }
            })
            .put("bring", JSONArray().apply {
                e.bring.forEach {
                    put(JSONObject().put("box", it.box).put("mail", it.mail).put("index", it.index).put("name", it.name)
                        .put("type", it.type).put("size", it.size))
                }
            })

        private fun parse(o: JSONObject): Entry {
            fun opt(name: String) = o.optString(name).ifEmpty { null }
            val files = o.optJSONArray("files") ?: JSONArray()
            val bring = o.optJSONArray("bring") ?: JSONArray()
            return Entry(
                id = o.getString("id"), state = State.entries.firstOrNull { it.name == o.optString("state") } ?: State.DRAFT,
                box = o.optString("box"), to = o.optString("to"), cc = o.optString("cc"), bcc = o.optString("bcc"),
                subject = o.optString("subject"), body = o.optString("body"), quote = opt("quote"), inReplyTo = opt("in_reply_to"),
                references = opt("references"), answerId = opt("answer_id"), replaces = opt("replaces"),
                files = (0 until files.length()).map { files.getJSONObject(it) }
                    .map { OrbitMailFile(it.optString("name"), it.optString("type"), File(it.optString("path"))) },
                bring = (0 until bring.length()).map { bring.getJSONObject(it) }.map {
                    Bring(it.optString("box"), it.optString("mail"), it.optInt("index"), it.optString("name"), it.optString("type"), it.optLong("size"))
                },
                problem = opt("problem")?.let { name -> PROBLEMS.entries.firstOrNull { it.value == name }?.key }, answer = o.optString("answer"),
                changedAt = o.optLong("changed_at"), from = opt("from"),
            )
        }

        private val PROBLEMS: Map<Int, String> = mapOf(
            R.string.orbit_mail_send_unknown to "unknown", R.string.orbit_mail_send_refused to "refused",
            R.string.orbit_mail_send_no_box to "no_box", R.string.orbit_mail_send_no_file to "no_file", R.string.orbit_mail_err_sign_in to "sign_in",
            R.string.orbit_mail_send_no_alias to "no_alias", R.string.orbit_mail_send_from_refused to "from_refused",
            R.string.orbit_mail_err_gone to "gone", R.string.orbit_mail_err_busy to "busy", R.string.orbit_mail_err_proxy to "proxy",
            R.string.orbit_mail_err_network to "network", R.string.orbit_mail_err_folder to "folder", R.string.orbit_mail_err_other to "other",
        )
    }
}

/** Sends one mail from the outbox when its time to be taken back is over and there is a network. */
class OrbitMailSendWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // No stored data is opened while the app migrates or restores; the mail waits for the next try.
        if (OperitApplication.initializeMainApplication(applicationContext) !=
            OperitApplication.MainApplicationInitResult.Initialized) return Result.retry()
        val orbitId = inputData.getString(OrbitMailOutbox.KEY_ORBIT) ?: return Result.success()
        val id = inputData.getString(OrbitMailOutbox.KEY_MAIL) ?: return Result.success()
        OrbitMailOutbox.of(applicationContext, orbitId).deliver(id)
        return Result.success()
    }
}

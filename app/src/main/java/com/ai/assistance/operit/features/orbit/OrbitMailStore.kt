package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.os.SystemClock
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * What the mail page shows of one Orbit's mailboxes. The newest page of each inbox is kept, encrypted
 * and outside backups, so the page opens with something to read; everything else lives in memory. A
 * change by the user (read, archived, deleted) shows at once and is put right again if the server
 * refuses it.
 */
internal class OrbitMailStore private constructor(private val context: Context, val orbitId: String) {
    /**
     * A folder of one mailbox, or a search in it. A [known] one is named by its role ([OrbitMailRoles]), whatever the
     * mailbox calls it; any other by its own name.
     */
    data class Place(val box: String, val folder: String, val query: String? = null, val known: Boolean = true) {
        val role: String? get() = folder.takeIf { known }
    }

    data class Slot(
        val items: List<OrbitMailItem> = emptyList(),
        /** Continues after the last item; null at the end. */
        val next: String? = null,
        /** When it was last read from the server; 0 for what an earlier session left. */
        val checkedAt: Long = 0L,
        val loading: Boolean = false,
        val loadingMore: Boolean = false,
        /** The last page read brought nothing new: a search may go on like this through the whole mailbox. */
        val dry: Boolean = false,
        /** What went wrong the last time, as a text of the app. */
        val problem: Int? = null,
    )

    /** Mail on its way to another folder, which the user can still take back. */
    class Move(val items: List<OrbitMailItem>, val role: String)

    private val _slots = MutableStateFlow<Map<Place, Slot>>(emptyMap())
    val slots: StateFlow<Map<Place, Slot>> = _slots.asStateFlow()
    private val _move = MutableStateFlow<Move?>(null)
    /** The last move, while it can be taken back. */
    val move: StateFlow<Move?> = _move.asStateFlow()
    private val _failure = MutableStateFlow<Failure?>(null)
    /** A change that did not go through, for the page to say; [consume] it once shown. */
    val failure: StateFlow<Failure?> = _failure.asStateFlow()

    class Failure(val action: Int, val reason: Int)

    fun consume(failure: Failure) { _failure.compareAndSet(failure, null) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadLock = Mutex()
    @Volatile private var loaded = false
    /** One read of a place at a time. */
    private val lanes = ConcurrentHashMap<Place, Mutex>()

    /**
     * What was changed, until a list read after the change says the same: read state, and the places mail is
     * [gone] from. By [OrbitMailItem.key]: two mailboxes may number their mail alike.
     */
    private class Change(val read: Boolean?, val gone: (Place) -> Boolean = { false }, @Volatile var doneAt: Long? = null)
    private val changes = ConcurrentHashMap<String, Change>()

    /** Puts [change] down for the mails [keys]. What was changed long ago is dropped: no read takes that long. */
    private fun note(keys: Collection<String>, change: Change) {
        val old = SystemClock.elapsedRealtime() - FORGET_CHANGE_MS
        changes.values.removeAll { one -> one.doneAt?.let { it < old } == true }
        keys.forEach { changes[it] = change }
    }

    private val opened = object : LinkedHashMap<String, OrbitMailContent>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OrbitMailContent>?) = size > OPENED
    }

    /** Summaries and translations of the mail. */
    val answers = OrbitMailAnswers(
        file = { OrbitSecretFile.forOrbit(context, orbitId, OrbitMailAnswers.STORE, OrbitMailAnswers.MAX_BYTES) },
        boxes = { OrbitMailClient.boxes(context, orbitId).mapTo(HashSet()) { it.id } })

    /**
     * Called on the main thread. At hand before this returns, or before anyone who looks for it later; written in the
     * background, also when the page is left meanwhile. Not started on [scope]'s own dispatcher: the write would not leave this thread.
     */
    fun keepAnswer(mail: OrbitMailContent, ask: OrbitMailAssist.Ask, english: Boolean, text: String) {
        scope.launch(Dispatchers.Main.immediate, CoroutineStart.UNDISPATCHED) { answers.keep(mail, ask, english, text) }
    }

    // ---- the kept inboxes ----

    private fun file() = OrbitSecretFile.forOrbit(context, orbitId, STORE, MAX_BYTES)

    /** Reads what an earlier session kept, once; mailboxes that are no longer connected are dropped. */
    suspend fun load() = loadLock.withLock {
        if (loaded) return@withLock
        withContext(Dispatchers.IO) {
            val kept = try {
                file().read()?.let(::parse).orEmpty()
            } catch (e: Exception) {
                // Only a copy of what the servers have: a broken one is thrown away.
                AppLogger.w(TAG, "Could not read the kept mail: ${e.javaClass.simpleName}")
                runCatching { file().delete() }
                emptyMap()
            }
            val boxes = runCatching { OrbitMailClient.boxes(context, orbitId).mapTo(HashSet()) { it.id } }.getOrNull()
            _slots.update { now -> kept.filterKeys { (boxes == null || it.box in boxes) && it !in now } + now }
        }
        loaded = true
    }

    private var saving: Job? = null

    /** Keeps the inboxes as they are in a moment, once for many changes. */
    private fun keepSoon() = synchronized(this) {
        saving?.cancel()
        saving = scope.launch {
            delay(SAVE_AFTER_MS)
            runCatching { save() }.exceptionOrNull()?.let {
                if (it is CancellationException) throw it
                AppLogger.w(TAG, "Could not keep the mail list: ${it.javaClass.simpleName}")
            }
        }
    }

    private suspend fun save() = withContext(Dispatchers.IO) { loadLock.withLock {
        if (!loaded || dropped) return@withLock
        val array = JSONArray()
        _slots.value.forEach { (place, slot) ->
            if (place.folder != OrbitMailRoles.INBOX || place.query != null || slot.checkedAt == 0L && slot.items.isEmpty()) return@forEach
            array.put(JSONObject().put("box", place.box).put("items", JSONArray().apply {
                slot.items.take(OrbitMailBox.MAX_LIST).forEach { put(json(it)) }
            }))
        }
        if (array.length() == 0) file().delete()
        else file().write(JSONObject().put("v", 1).put("inboxes", array).toString())
    } }

    @Volatile private var dropped = false

    // ---- reading ----

    /**
     * Reads the newest page of each of [places] again; those already being read are waited for. A folder a mailbox was
     * just found not to have is looked for again only when the user [asked].
     */
    suspend fun refresh(boxes: List<OrbitPostbox>, places: List<Place>, asked: Boolean) {
        load()
        val (skipped, read) = places.partition { !asked && missing(it) }
        skipped.forEach { place -> edit(place) { it.failed(R.string.orbit_mail_err_folder) } }
        coroutineScope {
            read.mapNotNull { place -> boxes.firstOrNull { it.id == place.box }?.let { it to place } }
                .map { (box, place) -> async { refresh(box, place) } }.awaitAll()
        }
    }

    /**
     * Reads the newest page of [place]; returns the mail that came in since the last read (none the first time).
     * [anew]: something was just changed there, so a read that began before does not do.
     */
    suspend fun refresh(box: OrbitPostbox, place: Place, anew: Boolean = false): List<OrbitMailItem> {
        load()
        if (box.needsSignIn) {
            edit(place) { it.copy(problem = R.string.orbit_mail_err_sign_in, loading = false) }
            return emptyList()
        }
        val asked = SystemClock.elapsedRealtime()
        return lanes.getOrPut(place) { Mutex() }.withLock {
            // Someone else read it while this one waited.
            val before = _slots.value[place]
            if (before != null && before.checkedAt > 0L && readAt[place]?.let { (if (anew) it.first else it.last) >= asked } == true) return@withLock emptyList()
            edit(place) { it.copy(loading = true) }
            try {
                val startedAt = SystemClock.elapsedRealtime()
                val known = before?.items.orEmpty().associateBy { it.id }
                val page = OrbitMailClient.page(context, orbitId, box, place, null, known)
                val fresh = applyChanges(place, page.items, startedAt).map { item ->
                    if (item.preview.isEmpty()) known[item.id]?.let { item.copy(preview = it.preview) } ?: item else item
                }
                readAt[place] = startedAt..SystemClock.elapsedRealtime()
                missingAt.remove(place.copy(query = null))
                edit(place) { old ->
                    join(old, fresh, page.next).copy(loading = false, problem = null, dry = fresh.isEmpty(), checkedAt = System.currentTimeMillis())
                }
                if (kept(place)) keepSoon()
                fillPreviews(box, place, fresh)
                if (before == null || box.id in removed) emptyList() else arrived(before.items, fresh)
            } catch (e: CancellationException) {
                edit(place) { it.copy(loading = false) }
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not read mail: ${e.javaClass.simpleName}")
                val problem = OrbitMailClient.problem(e)
                if (problem == R.string.orbit_mail_err_folder) missingAt[place.copy(query = null)] = SystemClock.elapsedRealtime()
                edit(place) { it.failed(problem) }
                emptyList()
            }
        }
    }

    /** When the last read of each place began and ended. */
    private val readAt = ConcurrentHashMap<Place, LongRange>()

    /** When a mailbox was found not to have a folder, for its searches too. */
    private val missingAt = ConcurrentHashMap<Place, Long>()

    private fun missing(place: Place) = missingAt[place.copy(query = null)]?.let { SystemClock.elapsedRealtime() - it < MISSING_MS } == true

    /** The server answered that the folder is not there: then neither is its mail. Any other [problem] leaves what is shown. */
    private fun Slot.failed(problem: Int): Slot =
        if (problem == R.string.orbit_mail_err_folder) Slot(checkedAt = System.currentTimeMillis(), problem = problem)
        else copy(loading = false, loadingMore = false, problem = problem)

    private fun kept(place: Place) = place.folder == OrbitMailRoles.INBOX && place.query == null

    /** Reads the page after what [place] shows. */
    suspend fun more(box: OrbitPostbox, place: Place) {
        lanes.getOrPut(place) { Mutex() }.withLock {
            val slot = _slots.value[place] ?: return
            val next = slot.next ?: return
            edit(place) { it.copy(loadingMore = true) }
            try {
                val startedAt = SystemClock.elapsedRealtime()
                val page = OrbitMailClient.page(context, orbitId, box, place, next, emptyMap())
                val more = applyChanges(place, page.items, startedAt)
                edit(place) { old ->
                    val there = old.items.mapTo(HashSet()) { it.id }
                    val new = more.filter { it.id !in there }
                    old.copy(items = old.items + new, next = page.next, loadingMore = false, dry = new.isEmpty(), problem = null)
                }
                fillPreviews(box, place, more)
            } catch (e: CancellationException) {
                edit(place) { it.copy(loadingMore = false) }
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Could not read more mail: ${e.javaClass.simpleName}")
                edit(place) { it.failed(OrbitMailClient.problem(e)) }
            }
        }
    }

    /** IMAP lists carry no preview; the newest mails get theirs a moment later. */
    private fun fillPreviews(box: OrbitPostbox, place: Place, items: List<OrbitMailItem>) {
        if (box.imap == null) return
        val wanted = items.filter { it.preview.isEmpty() && it.key !in previewed }.take(PREVIEWS)
        if (wanted.isEmpty()) return
        previewed += wanted.map { it.key }
        scope.launch {
            // A few at a time: a mail the user opens meanwhile waits only for these.
            for (some in wanted.chunked(PREVIEWS_AT_ONCE)) {
                if (box.id in removed) return@launch
                try {
                    val found = OrbitMailClient.previews(context, orbitId, box, some.map { it.id })
                        .mapValues { shorten(it.value) }.filterValues { it.isNotEmpty() }
                    if (found.isEmpty()) continue
                    change(box.id, { it.id in found }) { it.copy(preview = found.getValue(it.id)) }
                    if (kept(place)) keepSoon()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    previewed -= some.mapTo(HashSet()) { it.key }
                }
            }
        }
    }

    private val previewed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Drops a search once the page leaves it. */
    fun forgetSearches() = _slots.update { all -> all.filterKeys { it.query == null } }

    /** Mailboxes disconnected while the app runs: a read still under way brings nothing of them back. */
    private val removed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun edit(place: Place, change: (Slot) -> Slot) =
        _slots.update { if (place.box in removed) it else it + (place to change(it[place] ?: Slot())) }

    /** Changes the mails of [box] that [which] picks, in every list they are in. */
    private fun change(box: String, which: (OrbitMailItem) -> Boolean, to: (OrbitMailItem) -> OrbitMailItem) = _slots.update { all ->
        all.mapValues { (place, slot) ->
            if (place.box != box || slot.items.none(which)) slot
            else slot.copy(items = slot.items.map { if (which(it)) to(it) else it })
        }
    }

    /** What was changed since [startedAt], put over a list of [place] the server gave before it knew. */
    private fun applyChanges(place: Place, items: List<OrbitMailItem>, startedAt: Long): List<OrbitMailItem> {
        // What was moved away is in no later list; no read takes this long.
        changes.values.removeAll { change -> change.doneAt?.let { it < startedAt - FORGET_CHANGE_MS } == true }
        return items.mapNotNull { item ->
            val change = changes[item.key] ?: return@mapNotNull item
            val done = change.doneAt
            // It stays noted for the other lists: a read of one of them may have begun before.
            if (done != null && done < startedAt) return@mapNotNull item
            if (change.gone(place)) null else item.copy(unread = change.read?.not() ?: item.unread)
        }
    }

    /** A mail opened to read; the last few stay at hand. */
    suspend fun open(box: OrbitPostbox, id: String): OrbitMailContent {
        val key = mailKey(box.id, id)
        synchronized(opened) { opened[key] }?.let { return it }
        val content = try {
            OrbitMailClient.open(context, orbitId, box, id)
        } catch (e: Exception) {
            if (OrbitMailClient.gone(e)) remove(setOf(key))
            throw e
        }
        synchronized(opened) { if (box.id !in removed) opened[key] = content }
        val preview = shorten(content.text)
        if (preview.isNotEmpty()) change(box.id, { it.id == id && it.preview.isEmpty() }) { it.copy(preview = preview) }
        return content
    }

    fun find(box: String, id: String): OrbitMailItem? = _slots.value.entries.firstNotNullOfOrNull { (place, slot) ->
        if (place.box == box) slot.items.firstOrNull { it.id == id } else null
    }

    /** A mail opened before, if it is still at hand: it shows at once. */
    fun held(box: String, id: String): OrbitMailContent? = synchronized(opened) { opened[mailKey(box, id)] }

    /** Whether the mail [id] is junk now, or that cannot be told: one [held] may have been moved since. */
    suspend fun junk(box: OrbitPostbox, id: String): Boolean = try {
        OrbitMailClient.junk(context, orbitId, box, id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "Could not look where a mail is: ${e.javaClass.simpleName}")
        true
    }

    private class Folders(val list: List<OrbitMailFolder>, val readAt: Long)
    private val folderLists = ConcurrentHashMap<String, Folders>()
    private val folderLanes = ConcurrentHashMap<String, Mutex>()

    /** The folders of [box] as last read. */
    fun heldFolders(box: String): List<OrbitMailFolder>? = folderLists[box]?.list

    /** The folders of [box], read again unless that was just done, or is being done. */
    suspend fun folders(box: OrbitPostbox): List<OrbitMailFolder> = folderLanes.getOrPut(box.id) { Mutex() }.withLock {
        folderLists[box.id]?.takeIf { SystemClock.elapsedRealtime() - it.readAt < FOLDERS_FRESH_MS }?.list
            ?: OrbitMailClient.folders(context, orbitId, box).also {
                if (box.id !in removed) folderLists[box.id] = Folders(it, SystemClock.elapsedRealtime())
                found(box.id, it)
            }
    }

    /** The mailbox [box] has [folders]: one of them that was missing before is read when it is next looked at. */
    private fun found(box: String, folders: List<OrbitMailFolder>) {
        val there = { place: Place -> place.box == box && folders.any { if (place.known) it.role == place.folder else it.name == place.folder } }
        missingAt.keys.removeAll(there)
        _slots.update { all ->
            all.mapValues { (place, slot) -> if (slot.problem == R.string.orbit_mail_err_folder && there(place)) slot.copy(checkedAt = 0L) else slot }
        }
    }

    /** Everyone in the lists at hand, as "Name <a@b>", most recent first: whom to suggest while an address is typed. */
    fun people(): List<String> = _slots.value.values.flatMap { it.items }.sortedByDescending { it.date }
        .flatMap { OrbitMailClient.addresses(it.from) + OrbitMailClient.addresses(it.to) }
        .distinctBy { it.address.lowercase() }.map { OrbitMailBox.shown(it) }

    // ---- changing ----

    /**
     * Runs [act], which answers with what failed, over [ids] in the parts a service takes. Returns those
     * that are not known to be done, and why the first of them is not.
     */
    private suspend fun inParts(ids: List<String>, act: suspend (List<String>) -> Map<String, Exception>): Pair<List<String>, Exception?> {
        val left = ArrayList<String>()
        var problem: Exception? = null
        for (part in ids.chunked(OrbitMailBox.MAX_IDS)) {
            if (problem != null) { left += part; continue }
            val failed = try {
                act(part)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One mail that is not there any more needs nothing done.
                if (part.size == 1 && OrbitMailClient.gone(e)) emptyMap() else part.associateWith { e }
            }
            left += failed.keys
            problem = failed.values.firstOrNull()
        }
        return left to problem
    }

    /** Marks mail read or unread, at once here and then on the server. [quiet]: a failure is not worth telling. */
    fun mark(box: OrbitPostbox, ids: List<String>, read: Boolean, quiet: Boolean = false) {
        val change = Change(read)
        val before = ids.associateWith { id -> find(box.id, id)?.unread ?: held(box.id, id)?.unread }
        note(ids.map { mailKey(box.id, it) }, change)
        setUnread(box.id, ids.toSet(), !read)
        scope.launch {
            val (left, problem) = inParts(ids) { OrbitMailClient.mark(context, orbitId, box, it, read) }
            change.doneAt = SystemClock.elapsedRealtime()
            if (problem != null) {
                // Only what this change set goes back; a later one stands.
                val own = left.filter { changes.remove(mailKey(box.id, it), change) }
                own.forEach { id -> before[id]?.let { setUnread(box.id, setOf(id), it) } }
                AppLogger.w(TAG, "Could not mark mail: ${problem.javaClass.simpleName}")
                if (!quiet) _failure.value = Failure(R.string.orbit_mail_fail_mark, OrbitMailClient.problem(problem))
            }
            keepSoon()
        }
    }

    private fun setUnread(box: String, ids: Set<String>, unread: Boolean) {
        change(box, { it.id in ids && it.unread != unread }) { it.copy(unread = unread) }
        synchronized(opened) { opened.values.forEach { if (it.box == box && it.id in ids) it.unread = unread } }
        keepSoon()
    }

    /** Orbit's tool just marked mail on the server. The lists say so at once, also over a read of them that began before. */
    suspend fun markedByOrbit(box: String, ids: List<String>, read: Boolean) {
        load()
        note(ids.map { mailKey(box, it) }, Change(read, doneAt = SystemClock.elapsedRealtime()))
        setUnread(box, ids.toSet(), !read)
    }

    /** Orbit's tool just archived the mails [ids] on the server. They leave the lists they are no longer in. */
    suspend fun archivedByOrbit(box: OrbitPostbox, ids: List<String>) {
        load()
        val keys = ids.mapTo(HashSet()) { mailKey(box.id, it) }
        val gone = { place: Place -> place.box == box.id && archivingLeaves(box.web?.provider, place.role) }
        note(keys, Change(null, gone, doneAt = SystemClock.elapsedRealtime()))
        remove(keys, gone)
    }

    /**
     * Moves mail to the folder with [role]. It leaves the lists it will no longer be in at once; the servers are told
     * only after [UNDO_MS], so taking it back is simply not doing it. A second move sends the first on its way.
     */
    fun move(boxes: List<OrbitPostbox>, items: List<OrbitMailItem>, role: String): Unit = synchronized(this) {
        if (items.isEmpty()) return
        commitMove()
        val before = _slots.value.mapValues { (_, slot) -> slot.items }
        val leaves = { place: Place -> moveLeaves(boxes.firstOrNull { it.id == place.box }?.web?.provider, role, place.role) }
        val change = Change(null, leaves)
        note(items.map { it.key }, change)
        remove(items.mapTo(HashSet()) { it.key }, leaves)
        val move = Move(items, role)
        _move.value = move
        val commit = CompletableDeferred<Boolean>()
        pending = commit
        fun back(some: List<OrbitMailItem>) {
            some.forEach { changes.remove(it.key, change) }
            putBack(before, some)
        }
        scope.launch {
            val go = withTimeoutOrNull(UNDO_MS) { commit.await() } ?: true
            _move.compareAndSet(move, null)
            if (!go) {
                back(items)
                return@launch
            }
            val again = LinkedHashSet<Pair<OrbitPostbox, Place>>()
            items.groupBy { it.box }.forEach { (id, some) ->
                val box = boxes.firstOrNull { it.id == id } ?: return@forEach
                val (left, problem) = inParts(some.map { it.id }) { OrbitMailClient.move(context, orbitId, box, it, role) }
                // The list they went to shows them too, when it was looked at.
                val target = Place(id, role)
                if (left.size < some.size && target in _slots.value) again += box to target
                if (problem == null) return@forEach
                val stay = some.filter { it.id in left }
                back(stay)
                // Part of these may have gone through before it broke off: the lists they are in are read again.
                val keys = stay.mapTo(HashSet()) { it.key }
                before.forEach { (place, had) -> if (place.box == id && place.query == null && had.any { it.key in keys }) again += box to place }
                AppLogger.w(TAG, "Could not move mail: ${problem.javaClass.simpleName}")
                _failure.value = Failure(when (role) {
                    OrbitMailRoles.TRASH -> R.string.orbit_mail_fail_trash
                    OrbitMailRoles.ARCHIVE -> R.string.orbit_mail_fail_archive
                    else -> R.string.orbit_mail_fail_move
                }, OrbitMailClient.problem(problem))
            }
            change.doneAt = SystemClock.elapsedRealtime()
            keepSoon()
            again.forEach { (box, place) -> refresh(box, place, anew = true) }
        }
    }

    private var pending: CompletableDeferred<Boolean>? = null
    /** Takes the last move back. */
    fun undoMove() { synchronized(this) { pending?.complete(false) } }

    /** Does a waiting move now, as when the page closes. */
    fun commitMove() { synchronized(this) { pending?.complete(true) } }

    private fun remove(keys: Set<String>, from: (Place) -> Boolean = { true }) {
        _slots.update { all ->
            all.mapValues { (place, slot) ->
                if (slot.items.none { it.key in keys } || !from(place)) slot else slot.copy(items = slot.items.filter { it.key !in keys })
            }
        }
        keepSoon()
    }

    /** [items] back where they stood in each list. */
    private fun putBack(before: Map<Place, List<OrbitMailItem>>, items: List<OrbitMailItem>) {
        val keys = items.mapTo(HashSet()) { it.key }
        _slots.update { all ->
            all.mapValues { (place, slot) ->
                val back = before[place]?.filter { it.key in keys }.orEmpty().filter { b -> slot.items.none { it.key == b.key } }
                if (back.isEmpty()) slot else slot.copy(items = insert(slot.items, back))
            }
        }
        keepSoon()
    }

    /** The mailbox was disconnected: nothing of it stays. */
    private suspend fun forgetBox(box: String) {
        load()
        removed += box
        OrbitImapBox.forget(orbitId, box)
        _slots.update { all -> all.filterKeys { it.box != box } }
        changes.keys.removeAll { it.startsWith(mailKey(box, "")) }
        synchronized(opened) { opened.values.removeAll { it.box == box } }
        folderLists.remove(box)
        save()
    }

    companion object {
        private const val TAG = "OrbitMailStore"
        private const val STORE = "mailcache"
        private const val MAX_BYTES = 6_000_000
        private const val SAVE_AFTER_MS = 1_500L
        private const val OPENED = 12
        private const val PREVIEWS = 15
        private const val PREVIEWS_AT_ONCE = 3
        private const val FORGET_CHANGE_MS = 180_000L
        private const val MISSING_MS = 30 * 60_000L
        private const val FOLDERS_FRESH_MS = 60_000L
        const val PREVIEW_CHARS = 160
        /** How long a move can be taken back. */
        const val UNDO_MS = 5_000L

        private val stores = ConcurrentHashMap<String, OrbitMailStore>()

        fun of(context: Context, orbitId: String): OrbitMailStore =
            stores.getOrPut(orbitId) { OrbitMailStore(context.applicationContext, orbitId) }

        /** A mailbox was disconnected. Its kept mail goes too, whether or not the page was opened. */
        suspend fun boxRemoved(context: Context, orbitId: String, box: String) {
            val store = of(context, orbitId)
            listOf<suspend () -> Unit>({ store.answers.forgetBox(box) }, { store.forgetBox(box) }).forEach { forget ->
                try {
                    forget()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Could not drop a mailbox's kept mail: ${e.javaClass.simpleName}")
                }
            }
            OrbitMailSettings.boxRemoved(context, orbitId, box)
            OrbitMailWatch.boxRemoved(context, orbitId, box)
        }

        /** The Orbit is being deleted: nothing more is written; its files go with its other stores. */
        suspend fun forget(orbitId: String) {
            stores.remove(orbitId)?.let { store ->
                store.dropped = true
                store.scope.coroutineContext[Job]?.cancel()
                // A write already under way finishes before the files are removed.
                store.loadLock.withLock { }
                store.answers.close()
            }
        }

        /** A list's text on one line, cut to a preview. */
        internal fun shorten(text: String): String =
            text.take(PREVIEW_CHARS * 4).replace(Regex("[\\s\\u200B\\u200C\\u200D\\u034F\\uFEFF\\u00AD]+"), " ").trim().take(PREVIEW_CHARS)

        /** Whether archived mail leaves a folder with [role] in a mailbox of [provider] (null: IMAP). */
        internal fun archivingLeaves(provider: OrbitMailProvider?, role: String?): Boolean = when (provider) {
            // Only the inbox label comes off.
            OrbitMailProvider.GMAIL -> role == OrbitMailRoles.INBOX
            OrbitMailProvider.OUTLOOK -> role != OrbitMailRoles.ARCHIVE && role != OrbitMailRoles.ALL
            // Mail is numbered by folder: in the archive it is another one.
            null -> true
        }

        /** Whether mail moved to the folder with [target] leaves one with [role], as [archivingLeaves] has it. */
        internal fun moveLeaves(provider: OrbitMailProvider?, target: String, role: String?): Boolean = when {
            role == target -> false
            target == OrbitMailRoles.ARCHIVE -> archivingLeaves(provider, role)
            target == OrbitMailRoles.INBOX -> provider == null || role != OrbitMailRoles.ALL
            else -> true
        }

        /**
         * The newest page [fresh] over what was shown. Older pages already loaded stay when the new page
         * reaches into them; otherwise there may be a gap, and the list starts over.
         */
        internal fun join(old: Slot, fresh: List<OrbitMailItem>, next: String?): Slot {
            val ids = fresh.mapTo(HashSet()) { it.id }
            val last = old.items.indexOfLast { it.id in ids }
            val older = if (last < 0 || next == null) emptyList() else old.items.drop(last + 1)
            // Only older mail that came from a later page stays: what stood among the new page's and is gone was moved away.
            val stay = if (old.items.size <= OrbitMailBox.MAX_LIST) emptyList() else older
            return if (stay.isEmpty()) old.copy(items = fresh, next = next) else old.copy(items = fresh + stay, next = old.next)
        }

        /**
         * Mail in [fresh] that came in after everything in [before]. By date, not only by id: a mail
         * further down also turns up when newer ones are moved away, and a folder the server renumbered
         * has new ids for everything.
         */
        internal fun arrived(before: List<OrbitMailItem>, fresh: List<OrbitMailItem>): List<OrbitMailItem> {
            val known = before.mapTo(HashSet()) { it.id }
            val newest = before.maxOfOrNull { it.date } ?: 0L
            return fresh.filter { it.id !in known && it.date > newest }
        }

        /** [back] put into [list] by date, newest first. */
        internal fun insert(list: List<OrbitMailItem>, back: List<OrbitMailItem>): List<OrbitMailItem> {
            val out = list.toMutableList()
            back.forEach { item ->
                val at = out.indexOfFirst { it.date < item.date }
                if (at < 0) out += item else out.add(at, item)
            }
            return out
        }

        /**
         * Several places as one list, newest first. A place with more to load hides what is older than its
         * last mail in the others, so nothing turns up in the middle later.
         */
        internal fun merge(slots: List<Slot>): List<OrbitMailItem> {
            if (slots.size == 1) return slots[0].items
            val horizon = horizon(slots)
            return slots.flatMap { it.items }.filter { it.date >= horizon }.distinctBy { it.key }.sortedByDescending { it.date }
        }

        /**
         * The date down to which every place is loaded. An IMAP archive or trash lists mail in the order it was put there:
         * the oldest one counts, not the last, so what was shown is never hidden again by a page read later.
         */
        internal fun horizon(slots: List<Slot>): Long =
            slots.filter { it.next != null }.mapNotNull { slot -> slot.items.minOfOrNull { it.date } }.maxOrNull() ?: Long.MIN_VALUE

        /**
         * How far down [slot] was read, to tell which place of several to read on. By a few of its last mails: a single old
         * one among them would keep the rest of its folder out of sight until all others got as far down.
         */
        internal fun edge(slot: Slot?): Long = slot?.items?.takeLast(3)?.maxOfOrNull { it.date } ?: Long.MAX_VALUE

        private fun json(item: OrbitMailItem) = JSONObject().put("id", item.id).put("from", item.from.take(300)).put("to", item.to.take(300))
            .put("subject", item.subject.take(300)).put("date", item.date).put("unread", item.unread)
            .put("files", item.attachments).put("preview", item.preview.take(PREVIEW_CHARS)).put("quiet", item.quiet)

        private fun parse(text: String): Map<Place, Slot> {
            val inboxes = JSONObject(text).optJSONArray("inboxes") ?: return emptyMap()
            return (0 until inboxes.length()).map { inboxes.getJSONObject(it) }.associate { inbox ->
                val box = inbox.getString("box")
                val items = inbox.getJSONArray("items")
                Place(box, OrbitMailRoles.INBOX) to Slot((0 until items.length()).map { items.getJSONObject(it) }.map {
                    OrbitMailItem(it.getString("id"), box, it.optString("from"), it.optString("to"), it.optString("subject"),
                        it.optLong("date"), it.optBoolean("unread"), it.optBoolean("files"), it.optString("preview"), it.optBoolean("quiet"))
                })
            }
        }
    }
}

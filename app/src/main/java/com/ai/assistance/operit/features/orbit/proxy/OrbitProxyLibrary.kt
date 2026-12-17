package com.ai.assistance.operit.features.orbit.proxy

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.UUID

/** One saved profile: a subscription by link, or a file or pasted nodes ([url] empty). */
@Serializable
data class OrbitProfileEntry(
    val id: String,
    val label: String = "",
    val url: String = "",
    /** The subscription's `subscription-userinfo` header, as last sent. */
    val info: String = "",
    val updatedAt: Long = 0L,
    /** Minutes between automatic updates; 0 never. */
    val autoUpdateMinutes: Int = 0,
    val extras: OrbitProfileExtras = OrbitProfileExtras(),
)

/**
 * The saved profiles (FlClash's profiles page): each kept in its own file, one of them in use.
 * Using one hands its file to the proxy the way a new subscription always was (the one before
 * runs on if Concord cannot read it), so switching never leaves the proxy without a profile.
 */
object OrbitProxyLibrary {
    private const val TAG = "OrbitProxyLibrary"
    private const val PREFS = "orbit_proxy_profiles"
    private const val CHECK_EVERY_MS = 5 * 60_000L
    private const val RETRY_AFTER_MS = 15 * 60_000L

    private lateinit var context: Context
    private val json get() = OrbitProxyEngine.json
    private val serializer by lazy { ListSerializer(OrbitProfileEntry.serializer()) }
    private val lock = Mutex()
    /** One change of what is in use (switching, syncing, editing, deleting, restoring) at a time. */
    private val commit = Mutex()

    /**
     * Runs [block] as one change, with [commit] held, in the library's own scope: a page closed
     * meanwhile (its caller cancelled) never stops it halfway, between saving and putting back.
     */
    private suspend fun <T> tx(block: suspend () -> T): T = scope.async { commit.withLock { block() } }.await()

    /** Runs [block] in the library's own scope: its caller cancelled does not stop it. */
    suspend fun <T> detached(block: suspend () -> T): T = scope.async { block() }.await()

    /**
     * Runs [block] with no switch, update or edit of a profile alongside ([commit] held): an
     * approved plan change is checked, started and verified on one profile. The caller runs it in
     * its own scope; the lock order is plan lock, then this, then the manager's start lock.
     */
    suspend fun <T> serialized(block: suspend () -> T): T = commit.withLock { block() }
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private var autoJob: Job? = null
    private val lastTry = HashMap<String, Long>()
    private val _changes = MutableStateFlow(0)
    /** Bumped whenever a profile is added, changed, removed or put in use. */
    val changes: StateFlow<Int> = _changes

    fun bind(context: Context) {
        if (!this::context.isInitialized) this.context = context.applicationContext
    }

    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val settings get() = OrbitProxySettings.get(context)

    fun file(id: String): File = File(File(OrbitProxyEngine.home(context), "profiles").apply { mkdirs() }, "$id.yaml")

    /** Every profile, in the order added; the one Orbit had before the library becomes the first. */
    @Synchronized
    fun list(): List<OrbitProfileEntry> {
        prefs.getString("list", null)?.let { saved ->
            return runCatching { json.decodeFromString(serializer, saved) }.getOrElse { emptyList() }
        }
        val migrated = migrate()
        write(migrated)
        return migrated
    }

    private fun migrate(): List<OrbitProfileEntry> {
        val home = OrbitProxyEngine.home(context)
        val source = listOf(File(home, OrbitProxyEngine.NEXT), File(home, OrbitProxySettings.SOURCE)).firstOrNull { it.isFile && it.length() > 0 }
            ?: return emptyList()
        val id = newId()
        source.copyTo(file(id), overwrite = true)
        settings.setActiveProfileId(id)
        return listOf(OrbitProfileEntry(id, settings.profileLabel, settings.subscriptionUrl, settings.subscriptionInfo, settings.sourceUpdatedAt))
    }

    @Synchronized
    private fun write(entries: List<OrbitProfileEntry>) {
        prefs.edit().putString("list", json.encodeToString(serializer, entries)).commit()
        _changes.value++
    }

    fun get(id: String): OrbitProfileEntry? = list().firstOrNull { it.id == id }

    /** The profile the proxy uses (or will, once a waiting one runs). */
    fun current(): OrbitProfileEntry? = settings.activeProfileId.takeIf { it.isNotEmpty() }?.let(::get)

    @Synchronized
    private fun change(id: String, update: (OrbitProfileEntry) -> OrbitProfileEntry): OrbitProfileEntry? {
        val entries = list().toMutableList()
        val index = entries.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return null
        entries[index] = update(entries[index])
        write(entries)
        return entries[index]
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    /** A file sent along with a subscription, and its headers. */
    private class Download(val bytes: ByteArray, val info: String, val name: String?)

    /** Through the proxy when it is on (never around it), directly only while it is off. */
    private fun download(url: String): Download {
        val address = url.trim()
        require(address.startsWith("https://") || address.startsWith("http://")) { OrbitModuleText.get(R.string.orbit_proxy_msg_sub_address) }
        if (settings.enabled && OrbitNet.mode !is OrbitNet.Mode.Ready) {
            throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_not_ready))
        }
        val request = okhttp3.Request.Builder().url(address).header("User-Agent", OrbitProxyEngine.USER_AGENT).build()
        return OrbitNet.client(OrbitNet.Feature.SUBSCRIPTION).newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_sub_http, response.code))
            val bytes = response.body!!.byteStream().use(OrbitProxyEngine::readLimited)
            // As FlClash, the host names it when nothing else does.
            Download(bytes, response.headers["subscription-userinfo"].orEmpty().take(512),
                OrbitProxyManager.dispositionName(response.headers["content-disposition"]) ?: request.url.host)
        }
    }

    /** Downloads a new subscription and puts it in use. */
    suspend fun addSubscription(url: String, label: String = ""): Result<OrbitProfileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val got = download(url)
            val entry = OrbitProfileEntry(newId(), label.trim().ifEmpty { got.name.orEmpty() }.take(120), url.trim(), got.info, System.currentTimeMillis())
            tx {
                file(entry.id).writeBytes(got.bytes)
                lock.withLock { write(list() + entry) }
                useLocked(entry.id)
            }
            entry
        }
    }

    /** Keeps [bytes] (a profile file, or share links one a line) as a new profile and puts it in use. */
    suspend fun addFile(bytes: ByteArray, label: String, activate: Boolean = true): Result<OrbitProfileEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (bytes.isEmpty()) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_source_empty))
            val entry = OrbitProfileEntry(newId(), label.trim().take(120), "", "", System.currentTimeMillis())
            tx {
                file(entry.id).writeBytes(bytes)
                lock.withLock { write(list() + entry) }
                if (activate) useLocked(entry.id)
            }
            entry
        }
    }

    /**
     * What was pasted or scanned (FlClash's batch add): each link to a subscription becomes one,
     * and the share links among it become one profile of their own. Answers how many were added.
     */
    suspend fun addText(text: String, linksLabel: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val subscriptions = lines.filter { it.startsWith("http://") || it.startsWith("https://") }
            val shares = lines.filter { line -> line !in subscriptions && Regex("""^[a-zA-Z0-9+.-]+://""").containsMatchIn(line) }
            if (subscriptions.isEmpty() && shares.isEmpty()) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_paste_nothing))
            var added = 0
            var lastError: Throwable? = null
            subscriptions.forEach { url -> addSubscription(url).onSuccess { added++ }.onFailure { lastError = it } }
            if (shares.isNotEmpty()) addFile(shares.joinToString("\n").toByteArray(), linksLabel, activate = added == 0).onSuccess { added++ }.onFailure { lastError = it }
            if (added == 0) throw lastError ?: IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_paste_nothing))
            added
        }
    }

    /** Why a profile did not take: the proxy runs on with the one before. */
    private fun notTaken(): IllegalStateException =
        IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_failed, OrbitProxyManager.lastFailure.orEmpty().take(200)))

    /**
     * Puts [id] in use and starts the proxy with it, waiting for the answer: one that does not
     * run leaves the one before in use (and says so).
     */
    suspend fun use(id: String, still: (() -> Boolean)? = null): Result<Unit> = withContext(Dispatchers.IO) {
        // [still]: checked as part of the change, whether things are as the asker saw them.
        runCatching { tx { if (still != null && !still()) throw OrbitProxyManager.Outdated(); useLocked(id) } }
    }

    /** [use], with [commit] held. */
    private suspend fun useLocked(id: String, strict: Boolean = false) {
        run {
            val entry = get(id) ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            val bytes = file(id).takeIf { it.isFile }?.readBytes() ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            // The user picking a profile (the one in use too) after a restore that never finished
            // takes the settings as they are now, but only for this profile: no fallback to the
            // old file, which was never meant for them. Checked like a restore's own start; the
            // mark goes only once it runs (or, off, once nothing else is left to fall back to).
            val pending = !strict && settings.restorePending
            val home = OrbitProxyEngine.home(context)
            val source = java.io.File(home, OrbitProxySettings.SOURCE)
            val aside = java.io.File(home, SOURCE_ASIDE)
            var moved = false
            try {
                if (pending && !settings.enabled && source.isFile) {
                    aside.delete()
                    check(source.renameTo(aside)) { OrbitModuleText.get(R.string.orbit_proxy_msg_source_switch) }
                    moved = true
                }
                if (!OrbitProxyManager.keepSource(strict || pending, allowPending = pending) {
                        settings.saveSource(bytes, entry.url, entry.info, entry.label, id)
                    }) throw notTaken()
                if (pending) {
                    // Nothing from before is kept to go back to, moved now or by the restore cut off.
                    settings.sourceTaken()
                    aside.delete()
                    settings.saveRestorePending(false)
                }
            } catch (e: Throwable) {
                if (moved && !source.exists()) aside.renameTo(source)
                throw e
            } finally {
                _changes.value++
            }
        }
    }

    /**
     * Downloads [id] again. Answers whether it changed; the one in use is applied when it did.
     * The same file again changes only its usage and time. The one in use keeps its file until
     * the new one runs: one that does not is not kept.
     */
    suspend fun update(id: String, still: ((OrbitProfileEntry) -> Boolean)? = null): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching { tx {
            if (still != null && get(id)?.let(still) != true) throw OrbitProxyManager.Outdated()
            updateLocked(id)
        } }
    }

    /** [update], with [commit] held. */
    private suspend fun updateLocked(id: String): Boolean {
        return run {
            val entry = get(id) ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            if (entry.url.isEmpty()) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_no_url))
            val got = download(entry.url)
            val target = file(id)
            val same = target.isFile && target.readBytes().contentEquals(got.bytes)
            val active = id == settings.activeProfileId
            if (!same && active) {
                val label = entry.label.ifEmpty { got.name.orEmpty().take(120) }
                if (!OrbitProxyManager.keepSource { settings.saveSource(got.bytes, entry.url, got.info, label, id) }) {
                    _changes.value++
                    throw notTaken()
                }
            }
            if (!same) target.writeBytes(got.bytes)
            val updated = lock.withLock {
                change(id) { it.copy(info = got.info, updatedAt = System.currentTimeMillis(), label = it.label.ifEmpty { got.name.orEmpty().take(120) }) }
            } ?: return@run false
            if (active) {
                // The usage and time shown (and the name, when it had none).
                settings.subscriptionInfo = updated.info
                settings.sourceUpdatedAt = updated.updatedAt
                if (settings.profileLabel.isEmpty()) settings.profileLabel = updated.label
                _changes.value++
            }
            !same
        }
    }

    /** Changes what can be edited of [id] without its file; the one in use starts again with it. */
    suspend fun edit(id: String, label: String, url: String, autoUpdateMinutes: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { tx {
            val before = get(id) ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            val address = url.trim()
            if (address.isNotEmpty()) require(address.startsWith("https://") || address.startsWith("http://")) { OrbitModuleText.get(R.string.orbit_proxy_msg_sub_address) }
            lock.withLock { change(id) { it.copy(label = label.trim().take(120), url = address, autoUpdateMinutes = autoUpdateMinutes.coerceIn(0, 60 * 24 * 30)) } }
            if (id == settings.activeProfileId) {
                settings.profileLabel = label
                settings.subscriptionUrl = address
            }
            // A new link: its subscription replaces the file; one that cannot be had leaves the old link.
            if (address.isNotEmpty() && address != before.url) {
                runCatching { updateLocked(id) }.onFailure { error ->
                    lock.withLock { change(id) { it.copy(url = before.url) } }
                    if (id == settings.activeProfileId) settings.subscriptionUrl = before.url
                    throw error
                }
            }
            ensureAutoUpdate()
        } }
    }

    /**
     * The profile's own rules, nodes, groups and script. The one in use starts again with them;
     * when it does not come up, they are taken back and it starts as it was.
     */
    suspend fun setExtras(id: String, extras: OrbitProfileExtras): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { tx {
            val before = get(id)?.extras ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            lock.withLock { change(id) { it.copy(extras = extras) } } ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            if (id == settings.activeProfileId && !OrbitProxyManager.applyNow()) {
                val why = notTaken()
                lock.withLock { change(id) { it.copy(extras = before) } }
                OrbitProxyManager.applyNow()
                throw why
            }
        } }
    }

    /** The profile's file as it is (FlClash's editor), at most [limit] bytes. */
    fun readText(id: String, limit: Int = 4 * 1024 * 1024): String? =
        file(id).takeIf { it.isFile && it.length() <= limit }?.readText()

    /** Saves an edited file; the one in use runs it at once, and keeps its old file if it does not run. */
    suspend fun writeText(id: String, text: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { tx {
            val entry = get(id) ?: throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_gone))
            val bytes = text.toByteArray()
            if (bytes.isEmpty()) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_source_empty))
            if (id == settings.activeProfileId) {
                if (!OrbitProxyManager.keepSource { settings.saveSource(bytes, entry.url, entry.info, entry.label, id) }) {
                    _changes.value++
                    throw notTaken()
                }
            }
            file(id).writeBytes(bytes)
            lock.withLock { change(id) { it.copy(updatedAt = System.currentTimeMillis()) } }
            Unit
        } }
    }

    /** Removes [id]; the one in use (or the one a waiting one replaces) cannot go. */
    suspend fun delete(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { tx {
            if ((id == settings.activeProfileId && settings.hasSource) || id == settings.previousProfileId) {
                throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_profile_in_use))
            }
            lock.withLock { write(list().filter { it.id != id }) }
            file(id).delete()
            Unit
        } }
    }

    /**
     * Replaces every profile with those of a checked backup ([files] by id) and puts [active] in
     * use. The backup's profiles come in under new ids next to the old ones, which stay untouched
     * (their files, rules and scripts) for the proxy to go back to; they go only once the one
     * restored runs. When it does not, the backup's are taken out again.
     */
    suspend fun restore(
        entries: List<OrbitProfileEntry>,
        files: Map<String, ByteArray>,
        active: String,
        applySettings: () -> Unit,
        putBackSettings: () -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { tx {
            // Marked first, on disk: a restore cut off (Orbit killed) leaves the proxy closed
            // until the user restores again or picks a profile, never half the old, half the new.
            // One cut off before stays marked if this one fails too: its settings are what a
            // failure puts back.
            val wasPending = settings.restorePending
            if (!settings.saveRestorePending(true)) throw IllegalStateException(OrbitModuleText.get(R.string.orbit_proxy_msg_save_failed))
            val oldList = list()
            val ids = entries.associate { it.id to newId() }
            val incoming = entries.map { it.copy(id = ids.getValue(it.id)) }
            val home = OrbitProxyEngine.home(context)
            val source = java.io.File(home, OrbitProxySettings.SOURCE)
            val aside = java.io.File(home, SOURCE_ASIDE)
            var moved = false
            try {
                // The settings in the same change: no update or other restore runs between them
                // and the profiles.
                applySettings()
                entries.forEach { file(ids.getValue(it.id)).writeBytes(files.getValue(it.id)) }
                lock.withLock { write(oldList + incoming) }
                // Off, nothing can be checked now: the old file is moved out of the way (checked,
                // before anything is put in use) so no start falls back to it with the restored
                // settings, which were never meant for it.
                if (!settings.enabled && source.isFile) {
                    aside.delete()
                    check(source.renameTo(aside)) { OrbitModuleText.get(R.string.orbit_proxy_msg_source_switch) }
                    moved = true
                }
                useLocked(ids.getValue(active), strict = true)
            } catch (e: Throwable) {
                val sourceBack = !moved || source.exists() || aside.renameTo(source)
                lock.withLock { write(list().filter { it.id !in ids.values }) }
                ids.values.forEach { file(it).delete() }
                putBackSettings()
                // Only when all is as before; otherwise the proxy stays closed and says why.
                if (sourceBack && !wasPending) settings.saveRestorePending(false)
                _changes.value++
                throw e
            }
            // Off: the old profiles stay in the list (nothing is lost; the user can switch back to
            // one). A restored one that does not run keeps the network closed and says why.
            if (!settings.enabled) {
                settings.sourceTaken()
                aside.delete()
                settings.saveRestorePending(false)
                _changes.value++
                ensureAutoUpdate()
                return@tx
            }
            lock.withLock { write(incoming) }
            oldList.forEach { file(it.id).delete() }
            settings.saveRestorePending(false)
            _changes.value++
            ensureAutoUpdate()
        } }
    }

    /** Where a restore puts the old file while the proxy is off; never read by a start. */
    private const val SOURCE_ASIDE = "source.before-restore.yaml"

    /** Starts the automatic updates when a profile asks for them (FlClash's auto update interval). */
    fun ensureAutoUpdate() {
        if (!this::context.isInitialized) return
        if (autoJob?.isActive == true) return
        if (list().none { it.autoUpdateMinutes > 0 && it.url.isNotEmpty() }) return
        autoJob = scope.launch {
            while (true) {
                val due = list().filter { entry ->
                    val every = entry.autoUpdateMinutes * 60_000L
                    val now = System.currentTimeMillis()
                    entry.url.isNotEmpty() && every > 0 && now - entry.updatedAt >= every &&
                        now - (synchronized(lastTry) { lastTry[entry.id] } ?: 0L) >= minOf(every, RETRY_AFTER_MS)
                }
                if (list().none { it.autoUpdateMinutes > 0 && it.url.isNotEmpty() }) break
                due.forEach { entry ->
                    synchronized(lastTry) { lastTry[entry.id] = System.currentTimeMillis() }
                    update(entry.id).onFailure { AppLogger.w(TAG, "Auto update of ${entry.id} failed: ${it.javaClass.simpleName}") }
                }
                delay(CHECK_EVERY_MS)
            }
        }
    }
}

package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.Context
import android.os.SystemClock
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

/** An installed extension. [store] null: installed from a file no store signed. */
internal data class BrowserExtensionItem(
    val id: String,
    val enabled: Boolean,
    val store: BrowserExtensionStore?,
    val about: BrowserExtensionAbout,
)

/** A checked package, unpacked in [dir], that waits for the user's yes. */
internal data class BrowserExtensionPreview(
    val id: String,
    val store: BrowserExtensionStore?,
    val about: BrowserExtensionAbout,
    val dir: File,
)

internal enum class BrowserExtensionWork { DOWNLOADING, READING, INSTALLING, CHECKING }

/** What went well: [NEWER], the stores have newer versions; [LATEST], they have none. */
internal enum class BrowserExtensionNotice { INSTALLED, UPDATED, NEWER, LATEST }

internal data class BrowserExtensionsState(
    /** The login set all of this is about. */
    val profile: String = "",
    /** Null until read. */
    val items: List<BrowserExtensionItem>? = null,
    val listFailed: Boolean = false,
    val work: BrowserExtensionWork? = null,
    /** How far a download is, 0 to 1; null while unknown. */
    val progress: Float? = null,
    /** The engine takes longer than usual over an installation. */
    val slow: Boolean = false,
    val preview: BrowserExtensionPreview? = null,
    val problem: BrowserExtensionProblem? = null,
    val notice: BrowserExtensionNotice? = null,
    /** The newer versions the stores have, by ID. */
    val updates: Map<String, String> = emptyMap(),
)

/**
 * The browser's extensions. The engine keeps them for each login set and runs them from the folders
 * made here, so they also run in the pages Orbit works on with those logins; private tabs have none.
 * Called on the main thread.
 */
internal object BrowserExtensions {
    private const val TAG = "BrowserExtensions"
    private const val FOLDER = "browser_extensions"
    /** Holds a folder for each package that is being checked or waits for the user. */
    private const val WAITING = "_waiting"
    /** Ends the name of the mark beside a version's folder until the engine answered about it. */
    private const val UNFINISHED = ".unfinished"
    internal const val MAX_PACKAGE_BYTES = 200L shl 20
    private const val MAX_ANSWER_BYTES = 256L shl 10
    /** The engine first prepares all of a blocker's rules, which takes a while on a slow phone. */
    private const val SLOW_AFTER_MS = 60_000L
    /** By then the engine has surely read the extensions it has. */
    private const val SETTLED_AFTER_MS = 30_000L
    private const val PROGRESS_STEP = 0.02f

    /**
     * One thing being done for the user. Its [folder] is its own, so one that is still stopping
     * never meets the files of the next; [source] is a copy of the user's file, gone with it.
     */
    private class Task(val profile: String, val folder: File, val source: File?) {
        lateinit var job: Job
        @Volatile var call: Call? = null
        /** The folder holds a package that waits for the user. */
        var waits = false

        fun clean() {
            folder.deleteRecursively()
            source?.delete()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(BrowserExtensionsState())
    val state: StateFlow<BrowserExtensionsState> = _state
    /** One list at a time: the last one read is the newest. */
    private val listLock = Mutex()
    /** One change of a login set's extensions and their folders at a time. */
    private val changeLocks = ConcurrentHashMap<String, Mutex>()
    /** The task that shows; one it replaced changes nothing any more. */
    @Volatile private var current: Task? = null
    /** The installation under way for each login set. It runs to its end, also while another set shows. Main thread. */
    private val installs = HashMap<String, Task>()
    /** The version folders this process made; see [dropLeftovers]. */
    private val made: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** When each login set was first listed. Under [listLock]. */
    private val firstListed = HashMap<String, Long>()
    /** Names this process's folders, so the ones an earlier process left are known. */
    private val run = System.currentTimeMillis().toString()
    private var count = 0
    private var swept = false
    @Volatile private var languages: List<String> = emptyList()

    /** Outside files/: a restored backup replaces that folder, and the engine keeps running these. */
    private fun root(app: Context) = File(app.noBackupFilesDir, FOLDER)

    private fun home(app: Context, profile: String, id: String) = File(File(root(app), profile), id)

    private fun changeLock(profile: String): Mutex = changeLocks.computeIfAbsent(profile) { Mutex() }

    private fun engine(): BrowserEngine = BrowserEngines.current ?: throw BrowserExtensionException(BrowserExtensionProblem.ENGINE, "no engine")

    /** Changes what shows, unless it is about another login set by now. */
    private fun change(profile: String, block: (BrowserExtensionsState) -> BrowserExtensionsState) =
        _state.update { if (it.profile == profile) block(it) else it }

    /** Changes what shows, unless something else took [task]'s place. */
    private fun change(task: Task, block: (BrowserExtensionsState) -> BrowserExtensionsState) =
        _state.update { if (it.profile == task.profile && current === task) block(it) else it }

    /** Reads [profile]'s extensions again; [context] gives the language of their texts. */
    fun show(context: Context, profile: String) {
        languages = extensionLanguages(context.resources.configuration.locales[0] ?: Locale.getDefault())
        val app = context.applicationContext
        if (!swept) {
            swept = true
            scope.launch { File(root(app), WAITING).listFiles().orEmpty().filterNot { it.name.startsWith("$run-") }.forEach { it.deleteRecursively() } }
        }
        if (_state.value.profile != profile) {
            stop()
            current = installs[profile]
            _state.value = BrowserExtensionsState(profile = profile, work = BrowserExtensionWork.INSTALLING.takeIf { installing(profile) })
        }
        scope.launch { list(app, profile) }
    }

    private suspend fun list(app: Context, profile: String) = listLock.withLock {
        try {
            val engine = engine()
            val cold = !engine.isStarted
            // Starting the engine holds the main thread: the page asking slides in first.
            if (cold) delay(250)
            var found = withContext(Dispatchers.Main) { engine.listExtensions(profile) }
            // Just started, the engine may still be reading the ones it has.
            val kept = File(root(app), profile).list().orEmpty().toSet()
            var rounds = if (cold) 4 else 0
            while (rounds-- > 0 && !found.map { it.id }.containsAll(kept)) {
                delay(300)
                found = withContext(Dispatchers.Main) { engine.listExtensions(profile) }
            }
            val items = found.map { item(it) }.sortedBy { it.about.name.lowercase() }
            change(profile) { it.copy(items = items, listFailed = false) }
            val now = SystemClock.elapsedRealtime()
            dropLeftovers(app, profile, found, settled = now - firstListed.getOrPut(profile) { now } >= SETTLED_AFTER_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "The extensions could not be listed: ${e.message}")
            change(profile) { it.copy(listFailed = true) }
        }
    }

    /**
     * Removes what earlier processes left: versions the engine moved on from, and installations
     * they did not finish. What this process made stays, and so does the version it replaced: the
     * engine writes down where an extension is only a while later, and needs the old one if it is
     * killed before. Left to a later list while the folders are being changed.
     */
    private fun dropLeftovers(app: Context, profile: String, found: List<BrowserEngineExtension>, settled: Boolean) {
        val lock = changeLock(profile)
        if (!lock.tryLock()) return
        try {
            val running = found.associate { it.id to it.dir.name }
            for (home in File(root(app), profile).listFiles().orEmpty()) {
                val runs = running[home.name]
                val left = home.listFiles().orEmpty().filter { it.name.removeSuffix(UNFINISHED) !in made }
                when {
                    // Not listed is no proof that it is not installed: a crashed extension is not
                    // listed either. Only the mark tells.
                    runs == null -> if (settled) {
                        left.filter { it.name.endsWith(UNFINISHED) }.forEach { mark ->
                            File(home, mark.name.removeSuffix(UNFINISHED)).deleteRecursively()
                            mark.delete()
                        }
                        // Goes only when nothing is left in it.
                        home.delete()
                    }
                    // It runs from there since an earlier process: the others are over, and so is its mark.
                    runs !in made -> left.filter { it.name != runs }.forEach { it.deleteRecursively() }
                }
            }
        } finally {
            lock.unlock()
        }
    }

    private fun item(extension: BrowserEngineExtension): BrowserExtensionItem {
        val about = runCatching { readExtension(extension.dir, extension.id, languages) }
            .getOrElse { BrowserExtensionAbout(extension.name, extension.version) }
        val store = extension.dir.name.substringAfter('-', "")
        return BrowserExtensionItem(
            extension.id,
            extension.enabled,
            BrowserExtensionStore.entries.firstOrNull { it.id == store },
            about,
        )
    }

    private fun installing(profile: String = _state.value.profile): Boolean = profile in installs

    /** Stops what runs or waits for the user, and removes its files once it did. An installation only stops showing. */
    private fun stop() {
        val task = current ?: return
        current = null
        if (installs[task.profile] === task) return
        task.job.cancel()
        task.call?.cancel()
        scope.launch {
            task.job.join()
            task.clean()
        }
    }

    /** Does [block] and shows it as [work]; its failure shows as a problem. [stop] comes before. */
    private fun start(task: Task, work: BrowserExtensionWork, block: suspend (Task) -> Unit) {
        current = task
        _state.update { it.copy(work = work, progress = null, slow = false, preview = null, problem = null, notice = null) }
        task.job = scope.launch {
            var problem: BrowserExtensionProblem? = null
            try {
                block(task)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A stopped download fails too; nobody waits for its reason.
                coroutineContext.ensureActive()
                AppLogger.w(TAG, "$work failed: ${e.message}")
                val asking = _state.value.work.let { it == BrowserExtensionWork.DOWNLOADING || it == BrowserExtensionWork.CHECKING }
                problem = when {
                    e is BrowserExtensionException -> e.problem
                    e is IOException && asking -> BrowserExtensionProblem.DOWNLOAD
                    e is IOException -> BrowserExtensionProblem.FILES
                    else -> BrowserExtensionProblem.ENGINE
                }
            }
            if (!task.waits) task.clean()
            withContext(Dispatchers.Main) {
                if (installs[task.profile] === task) installs.remove(task.profile)
                change(task) { it.copy(work = null, progress = null, slow = false, problem = problem) }
            }
        }
    }

    private fun newTask(app: Context, source: File? = null) =
        Task(_state.value.profile, File(File(root(app), WAITING), "$run-${count++}"), source)

    /** Stops a download or check, or forgets the package that waits. An installation runs to its end. */
    fun cancel() {
        if (installing()) return
        stop()
        _state.update { it.copy(work = null, progress = null, preview = null, problem = null) }
    }

    /** The user read what went well or wrong. */
    fun dismiss() = _state.update { it.copy(problem = null, notice = null) }

    /** Downloads [link]'s package and shows what it is; [confirm] installs it. */
    fun fetch(context: Context, link: BrowserExtensionLink) {
        if (installing()) return
        stop()
        start(newTask(context.applicationContext), BrowserExtensionWork.DOWNLOADING) { task ->
            if (!task.folder.mkdirs()) throw BrowserExtensionException(BrowserExtensionProblem.FILES, "no folder for the package")
            val file = File(task.folder, "package.crx")
            download(task, link, file)
            prepare(task, file, link)
        }
    }

    /** Shows what the package at [path] is, a copy made for this; [confirm] installs it. */
    fun open(context: Context, path: String) {
        val file = File(path)
        if (installing()) {
            scope.launch { file.delete() }
            return
        }
        stop()
        start(newTask(context.applicationContext, source = file), BrowserExtensionWork.READING) { task ->
            if (file.length() > MAX_PACKAGE_BYTES) throw BrowserExtensionException(BrowserExtensionProblem.TOO_LARGE)
            if (!task.folder.mkdirs()) throw IOException("no folder for the package")
            prepare(task, file, link = null)
        }
    }

    private suspend fun prepare(task: Task, file: File, link: BrowserExtensionLink?) {
        change(task) { it.copy(work = BrowserExtensionWork.READING, progress = null) }
        val job = coroutineContext.job
        val check = { job.ensureActive() }
        val archive = File(task.folder, "package.zip")
        val signer = openCrx(file, archive, check)
        // What the store sent must be the extension that was asked for, signed by that store.
        if (link != null && (signer?.id != link.id || signer?.store != link.store)) {
            throw BrowserExtensionException(BrowserExtensionProblem.BAD_SIGNATURE, "${link.store} sent ${signer?.id} of ${signer?.store} for ${link.id}")
        }
        val dir = File(task.folder, "extension")
        unpackExtension(if (signer == null) file else archive, dir, check = check)
        archive.delete()
        file.delete()
        val engine = engine()
        val id = adoptExtension(dir, signer, engine.chromeFullVersion, engine.loadsExtensionPages)
        val about = readExtension(dir, id, languages)
        check()
        task.waits = true
        change(task) { it.copy(preview = BrowserExtensionPreview(id, signer?.store, about, dir)) }
    }

    /** Installs the package that waits, or updates the installed extension with its ID. */
    fun confirm(context: Context) {
        val app = context.applicationContext
        val waiting = current ?: return
        val preview = _state.value.preview ?: return
        val update = _state.value.items?.any { it.id == preview.id } == true
        val installation = Task(waiting.profile, waiting.folder, source = null)
        installs[installation.profile] = installation
        start(installation, BrowserExtensionWork.INSTALLING) { task ->
            changeLock(task.profile).withLock { install(app, task, preview) }
            list(app, task.profile)
            change(task) {
                it.copy(
                    updates = it.updates - preview.id,
                    notice = if (update) BrowserExtensionNotice.UPDATED else BrowserExtensionNotice.INSTALLED,
                )
            }
        }
    }

    private suspend fun install(app: Context, task: Task, preview: BrowserExtensionPreview) {
        val home = home(app, task.profile, preview.id)
        // A folder of its own for each version: the one that runs stays whole until the new one does.
        val dir = File(home, "${System.currentTimeMillis()}-${preview.store?.id ?: "file"}")
        val mark = File(home, dir.name + UNFINISHED)
        made += dir.name
        home.mkdirs()
        try {
            mark.createNewFile()
            if (!preview.dir.renameTo(dir)) throw IOException("the extension could not be moved")
            val engine = engine()
            val answer = CompletableDeferred<Pair<String?, String?>>()
            withContext(Dispatchers.Main) {
                engine.loadExtension(task.profile, dir) { id, error -> answer.complete(id to error) }
            }
            // Waited for to the end: until it answers, the engine may still take the folder.
            val (id, error) = withTimeoutOrNull(SLOW_AFTER_MS) { answer.await() } ?: run {
                change(task) { it.copy(slow = true) }
                answer.await()
            }
            if (id != preview.id) {
                if (id != null) withContext(Dispatchers.Main) { engine.removeExtension(task.profile, id) }
                throw BrowserExtensionException(BrowserExtensionProblem.ENGINE, "the engine answered $id: $error")
            }
        } catch (e: Throwable) {
            dir.deleteRecursively()
            mark.delete()
            // Goes only when no other version is in it.
            home.delete()
            throw e
        }
        // At once: with the mark a later process could take an installed extension for a leftover.
        mark.delete()
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean) {
        if (installing()) return
        val profile = _state.value.profile
        // The switch answers at once; the list read afterwards has the last word.
        change(profile) { state -> state.copy(items = state.items?.map { if (it.id == id) it.copy(enabled = enabled) else it }) }
        changeEngine(context.applicationContext, profile) { it.setExtensionEnabled(profile, id, enabled) }
    }

    /** Removes an extension with everything it stored. */
    fun remove(context: Context, id: String) {
        if (installing()) return
        val app = context.applicationContext
        val profile = _state.value.profile
        changeEngine(app, profile, onDone = { home(app, profile, id).deleteRecursively() }) { it.removeExtension(profile, id) }
    }

    /** Does [block] on the main thread and, if it worked, [onDone] off it. */
    private fun changeEngine(app: Context, profile: String, onDone: () -> Unit = {}, block: (BrowserEngine) -> Boolean) {
        dismiss()
        scope.launch {
            val done = changeLock(profile).withLock {
                runCatching { withContext(Dispatchers.Main) { block(engine()) } }
                    .onFailure { AppLogger.w(TAG, "An extension could not be changed: ${it.message}") }
                    .getOrDefault(false)
                    .also { if (it) onDone() }
            }
            if (!done) change(profile) { it.copy(problem = BrowserExtensionProblem.ENGINE) }
            list(app, profile)
        }
    }

    /** Asks the stores for newer versions of what came from them. */
    fun checkUpdates(context: Context) {
        if (installing()) return
        stop()
        val items = _state.value.items.orEmpty()
        start(newTask(context.applicationContext), BrowserExtensionWork.CHECKING) { task ->
            val engineVersion = engine().chromeFullVersion
            val newer = HashMap<String, String>()
            for (item in items) {
                val url = item.store?.updateUrl(item.id, item.about.version, engineVersion) ?: continue
                val answer = ask(task, url).use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    response.peekBody(MAX_ANSWER_BYTES).string()
                }
                val version = newestVersion(answer) ?: continue
                if (compareVersions(version, item.about.version) > 0) newer[item.id] = version
            }
            change(task) {
                it.copy(updates = newer, notice = if (newer.isEmpty()) BrowserExtensionNotice.LATEST else BrowserExtensionNotice.NEWER)
            }
        }
    }

    /** Follows Orbit's proxy, as every request of the app itself. */
    private suspend fun ask(task: Task, url: String): Response {
        val client = OrbitNet.builder(OrbitNet.Feature.DOWNLOAD)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val call = client.newCall(Request.Builder().url(url).build())
        task.call = call
        // Stopped before the call was known: nobody else would stop it.
        coroutineContext.ensureActive()
        return call.execute()
    }

    private suspend fun download(task: Task, link: BrowserExtensionLink, file: File) {
        ask(task, link.store.packageUrl(link.id, engine().chromeFullVersion)).use { response ->
            // The stores' answers for an extension they do not have, or not for this browser.
            if (response.code == 204 || response.code == 404) throw BrowserExtensionException(BrowserExtensionProblem.NOT_FOUND)
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty answer")
            val size = body.contentLength()
            if (size > MAX_PACKAGE_BYTES) throw BrowserExtensionException(BrowserExtensionProblem.TOO_LARGE)
            file.outputStream().use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                var shown = 0f
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    coroutineContext.ensureActive()
                    total += read
                    if (total > MAX_PACKAGE_BYTES) throw BrowserExtensionException(BrowserExtensionProblem.TOO_LARGE)
                    out.write(buffer, 0, read)
                    val done = if (size > 0) (total.toFloat() / size).coerceAtMost(1f) else 0f
                    if (done - shown >= PROGRESS_STEP) {
                        shown = done
                        change(task) { it.copy(progress = done) }
                    }
                }
            }
        }
    }

    /** The login set [profile] is gone, and its extensions with it. */
    fun forget(context: Context, profile: String) {
        val app = context.applicationContext
        if (_state.value.profile == profile) {
            stop()
            _state.value = BrowserExtensionsState()
        }
        scope.launch { changeLock(profile).withLock { File(root(app), profile).deleteRecursively() } }
    }
}

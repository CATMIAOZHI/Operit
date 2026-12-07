package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.HttpMultiPartDownloader
import com.ai.assistance.operit.features.orbit.OrbitSecretFile
import com.ai.assistance.operit.R
import java.io.File
import java.io.FileOutputStream
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val DOWNLOAD_SUPPORT_TAG = "BrowserDownloadSupport"
private const val BROWSER_DOWNLOAD_STATE_FILE = "browser_download_tasks.json"
private const val DEFAULT_BROWSER_DOWNLOAD_THREADS = 4
private const val DOWNLOAD_TYPE_HTTP = "http"
/** Carried out by the browser engine itself ([EngineDownload]): only the page can produce the file. */
private const val DOWNLOAD_TYPE_BROWSER = "browser"
private const val MAX_RENDERED_DOWNLOADS = 10
private const val MAX_REMEMBERED_DOWNLOAD_EVENTS = 64

internal enum class BrowserDownloadStatus(val wireName: String) {
    QUEUED("queued"),
    CONNECTING("connecting"),
    DOWNLOADING("downloading"),
    PAUSED("paused"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELED("canceled");

    companion object {
        fun fromWireName(value: String?): BrowserDownloadStatus =
            entries.firstOrNull { it.wireName == value } ?: FAILED
    }
}

internal enum class BrowserDownloadAction {
    PAUSE,
    RESUME,
    CANCEL,
    RETRY,
    DELETE_RECORD,
    DELETE_WITH_FILE
}

internal data class BrowserDownloadSegmentRecord(
    val index: Int,
    val startInclusive: Long,
    val endInclusive: Long,
    val tempPath: String
) {
    fun expectedLength(): Long =
        if (endInclusive >= startInclusive) {
            endInclusive - startInclusive + 1L
        } else {
            -1L
        }

    fun toJson(): JSONObject =
        JSONObject()
            .put("index", index)
            .put("start", startInclusive)
            .put("end", endInclusive)
            .put("temp_path", tempPath)

    companion object {
        fun fromJson(json: JSONObject): BrowserDownloadSegmentRecord =
            BrowserDownloadSegmentRecord(
                index = json.optInt("index"),
                startInclusive = json.optLong("start"),
                endInclusive = json.optLong("end"),
                tempPath = json.optString("temp_path")
            )
    }
}

internal data class BrowserDownloadTaskRecord(
    val id: String,
    val sessionId: String?,
    /** Whose logins started it, so one Orbit never sees another's downloads. */
    val profileName: String = BrowserProfiles.MAIN,
    /** The Orbit task whose page started it, so one task never sees another's downloads; null outside tasks. */
    val browserTaskId: String? = null,
    val type: String,
    val sourceUrl: String?,
    var destinationPath: String,
    var fileName: String,
    var headers: Map<String, String>,
    val createdAt: Long,
    var updatedAt: Long,
    var mimeType: String?,
    var status: BrowserDownloadStatus,
    var totalBytes: Long,
    var downloadedBytes: Long,
    var speedBytesPerSecond: Long,
    var supportsResume: Boolean,
    var threadCount: Int,
    var errorMessage: String?,
    var completedAt: Long?,
    val segments: MutableList<BrowserDownloadSegmentRecord> = mutableListOf(),
    /** Recorded, but its cookies or file data were still being read; such a record cannot resume. */
    var preparing: Boolean = false,
) {
    fun snapshot(): BrowserDownloadTaskRecord =
        copy(
            headers = LinkedHashMap(headers),
            segments = segments.map { it.copy() }.toMutableList()
        )

    fun activeOrPending(): Boolean =
        status == BrowserDownloadStatus.QUEUED ||
            status == BrowserDownloadStatus.CONNECTING ||
            status == BrowserDownloadStatus.DOWNLOADING

    /** Failed after it started; one that failed while still [preparing] has nothing to retry with. */
    fun supportsRetry(): Boolean = status == BrowserDownloadStatus.FAILED && !preparing

    fun supportsResumeAction(): Boolean =
        status == BrowserDownloadStatus.PAUSED || status == BrowserDownloadStatus.CANCELED

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("session_id", sessionId)
            .put("profile_name", profileName)
            .put("browser_task_id", browserTaskId)
            .put("type", type)
            .put("source_url", sourceUrl)
            .put("destination_path", destinationPath)
            .put("file_name", fileName)
            .put("created_at", createdAt)
            .put("updated_at", updatedAt)
            .put("mime_type", mimeType)
            .put("status", status.wireName)
            .put("total_bytes", totalBytes)
            .put("downloaded_bytes", downloadedBytes)
            .put("speed_bytes_per_second", speedBytesPerSecond)
            .put("supports_resume", supportsResume)
            .put("thread_count", threadCount)
            .put("error_message", errorMessage)
            .put("completed_at", completedAt)
            .put("preparing", preparing)
            .put(
                "headers",
                JSONObject().also { json ->
                    headers.forEach { (name, value) ->
                        json.put(name, value)
                    }
                }
            ).put(
                "segments",
                JSONArray().also { array ->
                    segments.forEach { segment ->
                        array.put(segment.toJson())
                    }
                }
            )

    companion object {
        fun fromJson(json: JSONObject): BrowserDownloadTaskRecord {
            val headersJson = json.optJSONObject("headers") ?: JSONObject()
            val headers = LinkedHashMap<String, String>()
            headersJson.keys().forEach { key ->
                headers[key] = headersJson.optString(key)
            }
            val segmentsJson = json.optJSONArray("segments") ?: JSONArray()
            val segments =
                MutableList(segmentsJson.length()) { index ->
                    BrowserDownloadSegmentRecord.fromJson(segmentsJson.getJSONObject(index))
                }
            return BrowserDownloadTaskRecord(
                id = json.optString("id"),
                sessionId = json.optString("session_id").ifBlank { null },
                profileName = json.optString("profile_name").ifBlank { BrowserProfiles.MAIN },
                browserTaskId = json.optString("browser_task_id").ifBlank { null },
                type = json.optString("type", DOWNLOAD_TYPE_HTTP),
                // Older records kept a data: link whole, the file itself.
                sourceUrl = json.optString("source_url").ifBlank { null }?.let(::recordedSourceUrl),
                destinationPath = json.optString("destination_path"),
                fileName = json.optString("file_name"),
                headers = headers,
                createdAt = json.optLong("created_at"),
                updatedAt = json.optLong("updated_at"),
                mimeType = cleanMimeType(json.optString("mime_type")),
                status = BrowserDownloadStatus.fromWireName(json.optString("status")),
                totalBytes = json.optLong("total_bytes"),
                downloadedBytes = json.optLong("downloaded_bytes"),
                speedBytesPerSecond = json.optLong("speed_bytes_per_second"),
                supportsResume = json.optBoolean("supports_resume"),
                threadCount = json.optInt("thread_count", DEFAULT_BROWSER_DOWNLOAD_THREADS),
                errorMessage = json.optString("error_message").ifBlank { null },
                completedAt = json.optLong("completed_at").takeIf { it > 0L },
                segments = segments,
                preparing = json.optBoolean("preparing"),
            )
        }
    }
}

/**
 * What a download record keeps of its link: a data: link is the file itself, so only its kind;
 * any other link whole, since resuming it after a restart needs every character.
 */
internal fun recordedSourceUrl(url: String): String? =
    when {
        url.startsWith("data:", ignoreCase = true) -> url.substringBefore(',').take(100).ifBlank { null }
        else -> url
    }

/** Carried out by the engine for the page ([EngineDownload]): it cannot be fetched again. */
internal fun BrowserDownloadTaskRecord.isEngineDownload(): Boolean = type == DOWNLOAD_TYPE_BROWSER

/** A MIME type a page handed over, cut to the type itself: never part of a data: link's payload. */
internal fun cleanMimeType(raw: String?): String? =
    raw?.substringBefore(',')?.substringBefore(';')?.trim()?.take(100)?.ifBlank { null }

/**
 * Who sees a download: one login profile and, inside it, one Orbit task (null: pages outside
 * tasks). [allTasks]: every task of the profile, for a caller outside any Orbit.
 */
internal data class BrowserDownloadOwner(val profile: String, val task: String?, val allTasks: Boolean = false) {
    fun owns(record: BrowserDownloadTaskRecord): Boolean =
        record.profileName == profile && (allTasks || record.browserTaskId == task)

    fun ownsEventOf(profileName: String, browserTaskId: String?): Boolean =
        profileName == profile && (allTasks || browserTaskId == task)

    companion object {
        fun of(session: StandardBrowserSessionTools.WebSession) = BrowserDownloadOwner(session.profileName, session.browserTaskId)

        /** The tool caller: its Orbit's profile and task, or everything of the main profile outside Orbits. */
        fun caller(): BrowserDownloadOwner {
            val profileScope = BrowserProfiles.currentScope()
            val taskScope = BrowserTaskScope.current()
            return BrowserDownloadOwner(
                profile = profileScope ?: BrowserProfiles.MAIN,
                task = taskScope,
                allTasks = profileScope == null && taskScope == null,
            )
        }
    }
}

private data class BrowserDownloadActiveControl(
    val job: Job,
    @Volatile var stopAction: BrowserDownloadAction? = null,
    /** The worker's own code ran to its end and recorded how the download ended. */
    @Volatile var settled: Boolean = false,
)

private data class BrowserDownloadInlinePayload(
    val bytes: ByteArray
)

internal class BrowserDownloadManager private constructor(
    private val appContext: Context
) {
    companion object {
        @Volatile
        private var instance: BrowserDownloadManager? = null

        fun getInstanceOrNull(): BrowserDownloadManager? = instance

        fun getInstance(context: Context): BrowserDownloadManager =
            instance ?: synchronized(this) {
                instance ?: BrowserDownloadManager(context.applicationContext).also {
                    instance = it
                }
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = LinkedHashMap<String, BrowserDownloadTaskRecord>()
    private val activeControls = ConcurrentHashMap<String, BrowserDownloadActiveControl>()
    private val inlinePayloads = ConcurrentHashMap<String, BrowserDownloadInlinePayload>()
    /** The engine's downloads still under way or paused, by task; gone once it ended or the app closed. */
    private val engineDownloads = ConcurrentHashMap<String, EngineDownload>()
    /** The part file each of [engineDownloads] is written to. */
    private val engineParts = ConcurrentHashMap<String, File>()
    /** Engine downloads given up before they ended: their watcher deletes a file they finish anyway. */
    private val discardedEngines: MutableSet<EngineDownload> = ConcurrentHashMap.newKeySet()
    /** Told the name an engine download is saved under, once its worker settled it; called once. */
    private val engineNamed = ConcurrentHashMap<String, (String) -> Unit>()
    private val stateStore = BrowserDownloadStore(
        OrbitSecretFile.forBrowserDownloads(appContext),
        File(appContext.filesDir, BROWSER_DOWNLOAD_STATE_FILE)
    )
    private val persistenceLock = Any()
    // The history is written whole and encrypted, then synced to disk: never on the caller's thread,
    // which is often the main one. One writer, and a write already waiting covers later changes.
    private val stateWriter =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "operit-download-state").apply { isDaemon = true }
        }
    private val writeQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile var storageUnavailable: Boolean = false
        private set

    @Volatile private var taskListener: ((BrowserDownloadTaskRecord, WebDownloadEvent) -> Unit)? = null
    @Volatile private var uiRefreshListener: (() -> Unit)? = null
    @Volatile private var lastUiDispatchAt: Long = 0L
    @Volatile private var lastPersistAt: Long = 0L
    @Volatile private var cachedProjection: BrowserDownloadProjection = EMPTY_BROWSER_DOWNLOAD_PROJECTION
    /** Latest event per login profile and Orbit task. */
    private val lastEvents = ConcurrentHashMap<Pair<String, String?>, Pair<Long, WebDownloadEvent>>()
    /** Downloads recorded but not yet started: their request headers or file data are still being read. */
    private val awaitingStart = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Downloads being deleted: they wait for their worker to stop, and never start again. */
    private val pendingDeletes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** The name the page gave each download still being prepared, to pick another one from if it is taken on disk. */
    private val suggestedNames = ConcurrentHashMap<String, String>()

    // After every field above: restoring the history reads them.
    init {
        loadState()
        normalizeRestoredTasks()
        rebuildProjection()
    }

    fun cachedProjection(): BrowserDownloadProjection = cachedProjection

    fun setTaskListener(listener: ((BrowserDownloadTaskRecord, WebDownloadEvent) -> Unit)?) {
        taskListener = listener
    }

    fun setUiRefreshListener(listener: (() -> Unit)?) {
        uiRefreshListener = listener
    }

    fun snapshotTasks(): List<BrowserDownloadTaskRecord> =
        synchronized(tasks) {
            tasks.values
                .map { it.snapshot() }
                .sortedWith(compareByDescending<BrowserDownloadTaskRecord> { it.updatedAt }.thenByDescending { it.createdAt })
        }

    fun latestSessionUpdateAt(sessionId: String): Long =
        synchronized(tasks) {
            tasks.values
                .asSequence()
                .filter { it.sessionId == sessionId }
                .maxOfOrNull { it.updatedAt }
                ?: 0L
        }

    // One Orbit task's event is looked up directly; only a caller outside Orbits looks through all.
    private fun latestEvent(owner: BrowserDownloadOwner): Pair<Long, WebDownloadEvent>? =
        if (!owner.allTasks) {
            lastEvents[owner.profile to owner.task]
        } else {
            lastEvents.entries
                .filter { (key, _) -> owner.ownsEventOf(key.first, key.second) }
                .maxByOrNull { it.value.first }
                ?.value
        }

    fun latestEventAt(owner: BrowserDownloadOwner): Long = latestEvent(owner)?.first ?: 0L

    fun latestEventAfter(marker: Long, owner: BrowserDownloadOwner): Pair<Long, WebDownloadEvent>? =
        latestEvent(owner)?.takeIf { it.first > marker }

    fun task(taskId: String): BrowserDownloadTaskRecord? =
        synchronized(tasks) { tasks[taskId]?.snapshot() }

    /**
     * A destination no other download holds: picked and recorded under one lock, so two downloads
     * of the same name started together never share a file. Call with [tasks] held.
     */
    private fun reserveDestination(suggestedFileName: String): File =
        resolveUniqueDestinationFile(suggestedFileName, reservedDestinations())

    /** Files unfinished downloads will write. Call with [tasks] held. */
    private fun reservedDestinations(): Set<String> =
        tasks.values.filter { it.status != BrowserDownloadStatus.COMPLETED }.mapTo(HashSet()) { it.destinationPath }

    /**
     * Records a download the page just asked for, so it shows in the list and to the AI at once; the
     * cookies it needs are read after, then [beginHttpDownload] starts it (or [failPrepared] ends it).
     */
    fun prepareHttpDownload(
        sessionId: String?,
        profileName: String,
        browserTaskId: String?,
        url: String,
        suggestedFileName: String,
        mimeType: String?,
    ): BrowserDownloadTaskRecord =
        prepare(sessionId, profileName, browserTaskId, DOWNLOAD_TYPE_HTTP, url, suggestedFileName, mimeType, -1L)

    /** True when the download started; false when it was paused, canceled or deleted meanwhile. */
    fun beginHttpDownload(taskId: String, headers: Map<String, String>): Boolean {
        settleDestination(taskId)
        synchronized(tasks) {
            val task = tasks[taskId] ?: return@synchronized
            task.headers = LinkedHashMap(headers)
            task.preparing = false
        }
        return startPrepared(taskId)
    }

    /** As [prepareHttpDownload], for a file the page hands over itself; [beginInlineDownload] gives its bytes. */
    fun prepareInlineDownload(
        sessionId: String?,
        profileName: String,
        browserTaskId: String?,
        type: String,
        suggestedFileName: String,
        mimeType: String?,
        sourceUrl: String?,
    ): BrowserDownloadTaskRecord =
        prepare(sessionId, profileName, browserTaskId, type, sourceUrl?.let(::recordedSourceUrl), suggestedFileName, mimeType, -1L)

    /** As [beginHttpDownload]. */
    fun beginInlineDownload(taskId: String, bytes: ByteArray): Boolean {
        settleDestination(taskId)
        synchronized(tasks) {
                val task = tasks[taskId] ?: return@synchronized
                task.totalBytes = bytes.size.toLong()
                task.segments.clear()
                task.segments +=
                    BrowserDownloadSegmentRecord(
                        index = 0,
                        startInclusive = 0L,
                        endInclusive = bytes.size.toLong() - 1L,
                        tempPath = buildSinglePartPath(File(task.destinationPath), taskId).absolutePath
                    )
                inlinePayloads[taskId] = BrowserDownloadInlinePayload(bytes)
                task.preparing = false
            }
        return startPrepared(taskId)
    }

    /**
     * Records a download the engine carries out and follows it ([runEngineTask]); the path the
     * engine is to write the file to and the download's id, or null when it was stopped before it
     * could start (the list says so).
     */
    fun startEngineDownload(
        sessionId: String?,
        profileName: String,
        browserTaskId: String?,
        download: EngineDownload,
        suggestedFileName: String,
        onNamed: (String) -> Unit,
    ): String? {
        val prepared = prepare(
            sessionId, profileName, browserTaskId, DOWNLOAD_TYPE_BROWSER, download.url, suggestedFileName,
            cleanMimeType(download.mimeType), download.progress.value.totalBytes,
        )
        // Named after the planned file, and kept so when that name moves ([settleDestination]): the
        // engine goes on writing here.
        val part = buildSinglePartPath(File(prepared.destinationPath), prepared.id)
        synchronized(tasks) {
            val task = tasks[prepared.id] ?: return@synchronized
            task.segments.clear()
            task.segments += BrowserDownloadSegmentRecord(0, 0L, -1L, part.absolutePath)
            // Paused, it stays with the engine to go on from where it was.
            task.supportsResume = true
            task.threadCount = 1
            task.preparing = false
        }
        // All three at once, under the lock actions take: one never sees the handle without the rest.
        synchronized(persistenceLock) {
            engineParts[prepared.id] = part
            engineNamed[prepared.id] = onNamed
            engineDownloads[prepared.id] = download
        }
        watchEngineDownload(prepared.id, download, part)
        if (startPrepared(prepared.id)) return part.absolutePath
        synchronized(persistenceLock) {
            // An action may have let go of the handle already; the rest goes either way.
            engineDownloads.remove(prepared.id, download)
            engineParts.remove(prepared.id)
            engineNamed.remove(prepared.id)
        }
        failPrepared(prepared.id, "The page's download could not start.")
        return null
    }

    /** Forgets the engine's download [taskId] if it is still [download]: handle, part path, pending toast. True when it was. */
    private fun dropEngine(taskId: String, download: EngineDownload): Boolean {
        if (!engineDownloads.remove(taskId, download)) return false
        engineParts.remove(taskId)
        engineNamed.remove(taskId)
        return true
    }

    /**
     * Gives up the engine's download [taskId] for good (canceled, deleted, storage gone): the engine
     * stops, and whatever it wrote to its part file is deleted, now or when it ends (the part is its
     * own and never resumed). Under [persistenceLock], like the watcher that sees it end.
     */
    private fun releaseEngine(taskId: String) {
        engineNamed.remove(taskId)
        val download = engineDownloads.remove(taskId) ?: return
        val part = engineParts.remove(taskId)
        download.cancel()
        if (!download.progress.value.ended) {
            discardedEngines += download
        } else if (part != null) {
            scope.launch { runCatching { part.delete() } }
        }
    }

    /**
     * Watches for the engine's download ending however it ends, also while no worker follows it
     * (paused): a paused one that ended goes back to a worker to be saved or failed; one whose
     * record was deleted meanwhile leaves no file behind.
     */
    private fun watchEngineDownload(taskId: String, download: EngineDownload, part: File) {
        scope.launch {
            download.progress.first { it.ended }
            // Decided under the lock, the file deleted after it: actions wait on this lock, often from the main thread.
            val discard = synchronized(persistenceLock) {
                if (discardedEngines.remove(download)) {
                    // Given up before it ended: nothing saves what it wrote.
                    return@synchronized true
                }
                val status = synchronized(tasks) { tasks[taskId]?.status }
                if (status == null) {
                    dropEngine(taskId, download)
                    true
                } else if (status == BrowserDownloadStatus.CANCELED) {
                    // Ended just as it was canceled: what it wrote is no longer wanted.
                    dropEngine(taskId, download)
                    true
                } else {
                    settleEndedEngineDownload(taskId)
                    false
                }
            }
            if (discard) runCatching { part.delete() }
        }
    }

    /**
     * An engine download that ended while paused, with no worker to see it, is queued for one: the
     * worker saves the file or records why it failed. Under [persistenceLock].
     */
    private fun settleEndedEngineDownload(taskId: String) {
        val download = engineDownloads[taskId] ?: return
        if (!download.progress.value.ended || activeControls.containsKey(taskId) || taskId in pendingDeletes) return
        if (synchronized(tasks) { tasks[taskId]?.status } != BrowserDownloadStatus.PAUSED) return
        if (storageUnavailable) {
            // No worker can save it now: let go of the engine's download and say why it stopped.
            releaseEngine(taskId)
            mutateTask(taskId, eventStatus = "failed") { task ->
                task.status = BrowserDownloadStatus.FAILED
                task.errorMessage = download.progress.value.error ?: "Download storage unavailable"
                task.speedBytesPerSecond = 0L
            }
            return
        }
        // It already ended: a "download started" toast would come too late.
        engineNamed.remove(taskId)
        mutateTask(taskId, eventStatus = "queued") { task -> task.status = BrowserDownloadStatus.QUEUED }
        startWorker(taskId)
    }

    /**
     * Starts a prepared download unless it was paused, canceled or deleted while it was being
     * prepared: decided under the same lock as those actions, on its state at that moment. True
     * when it started.
     */
    private fun startPrepared(taskId: String): Boolean {
        val started = synchronized(persistenceLock) {
            awaitingStart.remove(taskId)
            if (!storageUnavailable) startWorker(taskId)
            activeControls.containsKey(taskId)
        }
        persistState(force = true)
        return started
    }

    /** A prepared download that could not start (no cookies, bad data): failed, unless the user already stopped it. */
    fun failPrepared(taskId: String, message: String) {
        suggestedNames.remove(taskId)
        synchronized(persistenceLock) {
            awaitingStart.remove(taskId)
            val queued = synchronized(tasks) { tasks[taskId]?.status == BrowserDownloadStatus.QUEUED }
            if (!queued) return
            mutateTask(taskId, eventStatus = "failed") { task ->
                task.status = BrowserDownloadStatus.FAILED
                task.errorMessage = message
                task.speedBytesPerSecond = 0L
            }
        }
    }

    private fun prepare(
        sessionId: String?,
        profileName: String,
        browserTaskId: String?,
        type: String,
        sourceUrl: String?,
        suggestedFileName: String,
        mimeType: String?,
        totalBytes: Long,
    ): BrowserDownloadTaskRecord {
        checkStorage()
        val now = System.currentTimeMillis()
        val task =
            synchronized(tasks) {
                // Called on the main thread: only the names other downloads hold count here. The
                // disk is looked at in the background before it starts ([settleDestination]).
                val destination = resolveUniqueDestinationFile(suggestedFileName, reservedDestinations(), checkDisk = false)
                BrowserDownloadTaskRecord(
                    id = UUID.randomUUID().toString(),
                    sessionId = sessionId,
                    profileName = profileName,
                    browserTaskId = browserTaskId,
                    type = type,
                    sourceUrl = sourceUrl,
                    destinationPath = destination.absolutePath,
                    fileName = destination.name,
                    headers = emptyMap(),
                    createdAt = now,
                    updatedAt = now,
                    mimeType = mimeType,
                    status = BrowserDownloadStatus.QUEUED,
                    totalBytes = totalBytes,
                    downloadedBytes = 0L,
                    speedBytesPerSecond = 0L,
                    supportsResume = false,
                    threadCount = if (type == DOWNLOAD_TYPE_HTTP) DEFAULT_BROWSER_DOWNLOAD_THREADS else 1,
                    errorMessage = null,
                    completedAt = null,
                    preparing = true,
                ).also {
                    tasks[it.id] = it
                    awaitingStart += it.id
                    suggestedNames[it.id] = suggestedFileName
                }
            }
        persistState(force = true)
        notifyTaskChanged(task, buildTaskEvent(task, "started"), forceUi = true)
        return task.snapshot()
    }

    /**
     * A download about to start moves off a name a file on disk already has (another app's file,
     * or one saved before): looked at here, in the background, before its part files are named.
     */
    private fun settleDestination(taskId: String) {
        val suggested = suggestedNames.remove(taskId) ?: return
        val planned = synchronized(tasks) { tasks[taskId]?.destinationPath } ?: return
        if (!takenOnDisk(File(planned))) return
        var pick = resolveUniqueDestinationFile(suggested, synchronized(tasks) { reservedDestinations() })
        mutateTask(taskId) { task ->
            // Another download took that name meanwhile (rare): picked again under the list's lock.
            if (pick.absolutePath in reservedDestinations()) pick = reserveDestination(suggested)
            task.destinationPath = pick.absolutePath
            task.fileName = pick.name
        }
    }

    fun performAction(taskId: String, action: BrowserDownloadAction) {
        // Same lock as starting a worker: an action and a download being started never interleave.
        synchronized(persistenceLock) {
            // Checked under the lock: a storage failure recorded meanwhile stops every action.
            checkStorage()
            when (action) {
                BrowserDownloadAction.PAUSE -> pauseTask(taskId)
                BrowserDownloadAction.RESUME -> resumeTask(taskId)
                BrowserDownloadAction.CANCEL -> cancelTask(taskId)
                BrowserDownloadAction.RETRY -> retryTask(taskId)
                BrowserDownloadAction.DELETE_RECORD -> deleteTask(taskId, deleteFile = false)
                BrowserDownloadAction.DELETE_WITH_FILE -> deleteTask(taskId, deleteFile = true)
            }
        }
    }

    fun renderDownloads(owner: BrowserDownloadOwner, marker: Long = 0L, includeAll: Boolean = false): String? {
        if (storageUnavailable) return appContext.getString(R.string.web_session_download_storage_unavailable)
        val visibleTasks =
            snapshotTasks()
                .filter { owner.owns(it) }
                .filter { includeAll || it.updatedAt > marker || it.activeOrPending() }
        if (visibleTasks.isEmpty()) {
            return null
        }
        val shown = visibleTasks.take(MAX_RENDERED_DOWNLOADS)
        val body = shown.joinToString("\n\n") { task -> renderTask(task) }
        val hidden = visibleTasks.size - shown.size
        return if (hidden > 0) "$body\n\n- $hidden older downloads not shown. Use browser_downloads with action=list and offset to see them." else body
    }

    fun renderTask(task: BrowserDownloadTaskRecord): String =
        buildString {
            appendLine("- Download ID: ${task.id}")
            appendLine("- File: ${task.fileName}")
            appendLine("- Status: ${task.status.wireName}")
            appendLine("- Type: ${task.type}")
            if (!task.sourceUrl.isNullOrBlank()) {
                appendLine("- URL: ${task.sourceUrl.take(500)}")
            }
            if (task.totalBytes > 0L) {
                appendLine("- Progress: ${formatTaskProgress(task)}")
            } else if (task.downloadedBytes > 0L) {
                appendLine("- Downloaded: ${formatBytes(task.downloadedBytes)}")
            }
            if (task.speedBytesPerSecond > 0L) {
                appendLine("- Speed: ${formatBytes(task.speedBytesPerSecond)}/s")
            }
            if (task.status == BrowserDownloadStatus.COMPLETED) appendLine("- Saved path: ${task.destinationPath}")
            // The engine's own download goes on only while the engine still holds it.
            val resumable = if (task.type == DOWNLOAD_TYPE_BROWSER) hasSource(task) else task.supportsResume
            appendLine("- Resume supported: ${if (resumable) "yes" else "no"}")
            if (!task.errorMessage.isNullOrBlank()) {
                append("- Error: ${task.errorMessage}")
            }
        }.trim()

    fun tasksFor(owner: BrowserDownloadOwner): List<BrowserDownloadTaskRecord> =
        snapshotTasks().filter { owner.owns(it) }

    /** Blocks until the task stops running or [timeoutMs] passes. Null: no such task of this owner. */
    fun awaitFinished(taskId: String, owner: BrowserDownloadOwner, timeoutMs: Long): BrowserDownloadTaskRecord? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val task = task(taskId)?.takeIf { owner.owns(it) } ?: return null
            if (!task.activeOrPending() || System.currentTimeMillis() >= deadline) return task
            Thread.sleep(250L)
        }
    }

    private fun pauseTask(taskId: String) {
        val control = activeControls[taskId]
        // A page's download whose worker already took it as ended (its handle gone) is being saved or
        // failed: pausing would hide how it ended, and there is nothing left to resume.
        if (control != null && !engineDownloads.containsKey(taskId) &&
            synchronized(tasks) { tasks[taskId]?.type } == DOWNLOAD_TYPE_BROWSER
        ) return
        // The engine is told at once, whatever its worker is doing; going on resumes it.
        engineDownloads[taskId]?.pause()
        if (control != null) {
            control.stopAction = BrowserDownloadAction.PAUSE
            control.job.cancel(CancellationException("pause requested"))
            return
        }
        mutateTask(taskId, eventStatus = "paused") { task ->
            if (task.activeOrPending()) {
                task.status = BrowserDownloadStatus.PAUSED
                task.speedBytesPerSecond = 0L
                task.errorMessage = null
            }
        }
    }

    private fun cancelTask(taskId: String) {
        val control = activeControls[taskId]
        // Marked before the engine's handle goes, so its worker never takes the missing handle for a failure.
        control?.stopAction = BrowserDownloadAction.CANCEL
        // Ends with the engine before the list changes, so the list never offers to resume it.
        releaseEngine(taskId)
        if (control != null) {
            control.job.cancel(CancellationException("cancel requested"))
            return
        }
        mutateTask(taskId, eventStatus = "canceled") { task ->
            if (task.status != BrowserDownloadStatus.COMPLETED) {
                task.status = BrowserDownloadStatus.CANCELED
                task.speedBytesPerSecond = 0L
                task.errorMessage = null
            }
        }
    }

    private fun resumeTask(taskId: String) {
        val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        if (!canResume(task) || taskId in pendingDeletes) {
            return
        }
        if (!task.supportsResume) {
            clearTemporaryArtifacts(task)
        }
        mutateTask(taskId, eventStatus = "queued") { current ->
            current.status = BrowserDownloadStatus.QUEUED
            current.errorMessage = null
            current.speedBytesPerSecond = 0L
            current.completedAt = null
            current.downloadedBytes = if (current.supportsResume) current.downloadedBytes else 0L
            resetSegmentsForRestart(current)
        }
        // An old worker still finishing starts this one when it is gone, unless a later action says otherwise.
        activeControls[taskId]?.stopAction = BrowserDownloadAction.RESUME
        // Told here, in order with pausing (both under this lock): a worker never resumes it by itself.
        engineDownloads[taskId]?.resume()
        startWorker(taskId)
    }

    private fun retryTask(taskId: String) {
        val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        if (!canRetry(task) || taskId in pendingDeletes) {
            return
        }
        if (!task.supportsResume) {
            clearTemporaryArtifacts(task)
        }
        mutateTask(taskId, eventStatus = "queued") { current ->
            current.status = BrowserDownloadStatus.QUEUED
            current.errorMessage = null
            current.speedBytesPerSecond = 0L
            current.completedAt = null
            current.downloadedBytes = if (current.supportsResume) current.downloadedBytes else 0L
            resetSegmentsForRestart(current)
        }
        activeControls[taskId]?.stopAction = BrowserDownloadAction.RETRY
        engineDownloads[taskId]?.resume()
        startWorker(taskId)
    }

    private fun deleteTask(taskId: String, deleteFile: Boolean) {
        // From here on nothing restarts it: resume, retry and a finishing worker leave it alone.
        pendingDeletes += taskId
        val control = activeControls[taskId]
        if (control != null) {
            // Marked before the engine's handle goes, as for canceling.
            control.stopAction =
                if (deleteFile) {
                    BrowserDownloadAction.DELETE_WITH_FILE
                } else {
                    BrowserDownloadAction.DELETE_RECORD
                }
            releaseEngine(taskId)
            scope.launch {
                runCatching {
                    control.job.cancel(CancellationException("delete requested"))
                    control.job.join()
                }
                deleteTaskArtifacts(taskId, deleteFile)
            }
            return
        }
        releaseEngine(taskId)
        deleteTaskArtifacts(taskId, deleteFile)
    }

    /**
     * Paused or canceled and able to go on: one that never got its cookies or data (the app closed
     * while they were read) only goes on while they are still being read, and a file the page
     * handed over only while its bytes are still here (they are kept in memory, not past a restart).
     */
    fun canResume(task: BrowserDownloadTaskRecord): Boolean =
        task.supportsResumeAction() && (!task.preparing || task.id in awaitingStart) && hasSource(task)

    /** Failed and able to run again: see [canResume] for a file the page handed over. */
    fun canRetry(task: BrowserDownloadTaskRecord): Boolean = task.supportsRetry() && hasSource(task)

    private fun hasSource(task: BrowserDownloadTaskRecord): Boolean =
        if (task.type == DOWNLOAD_TYPE_BROWSER) {
            // Only while the engine still holds it, not yet ended.
            engineDownloads[task.id]?.progress?.value?.ended == false
        } else {
            task.type == DOWNLOAD_TYPE_HTTP || inlinePayloads.containsKey(task.id) || task.id in awaitingStart
        }

    private fun startWorker(taskId: String): Unit = synchronized(persistenceLock) {
        checkStorage()
        // A download still reading its cookies or data starts once they are in, not before.
        if (activeControls.containsKey(taskId) || taskId in awaitingStart || taskId in pendingDeletes) {
            return@synchronized
        }
        // Only a download waiting to run: one paused, canceled or deleted meanwhile stays as it is.
        if (synchronized(tasks) { tasks[taskId]?.status } != BrowserDownloadStatus.QUEUED) {
            return@synchronized
        }
        lateinit var control: BrowserDownloadActiveControl
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return@launch
                try {
                    when (task.type) {
                        DOWNLOAD_TYPE_HTTP -> runHttpTask(taskId)
                        DOWNLOAD_TYPE_BROWSER -> runEngineTask(taskId)
                        else -> runInlineTask(taskId)
                    }
                } finally {
                    control.settled = true
                }
            }
        control = BrowserDownloadActiveControl(job = job)
        activeControls[taskId] = control
        // Runs however the job ends, also when it is canceled before its code ever ran.
        job.invokeOnCompletion {
            runCatching { workerEnded(taskId, control) }
                .onFailure { AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Download worker cleanup failed: ${it.javaClass.simpleName}") }
        }
        job.start()
    }

    /**
     * One worker is gone: its control is removed (only its own, never a newer one), a worker
     * stopped before it ran gets the state its stop asked for, and a download resumed while the
     * old worker was finishing starts now. Under the same lock as actions and starting workers.
     */
    private fun workerEnded(taskId: String, control: BrowserDownloadActiveControl) {
        synchronized(persistenceLock) {
            try {
                applyWorkerEnd(taskId, control)
            } finally {
                // An engine download that ended while this worker stopped has no one else to see it.
                settleEndedEngineDownload(taskId)
            }
        }
    }

    /** [workerEnded]'s state changes. Under [persistenceLock]. */
    private fun applyWorkerEnd(taskId: String, control: BrowserDownloadActiveControl) {
        activeControls.remove(taskId, control)
        val status = synchronized(tasks) { tasks[taskId]?.status } ?: return
        if (!control.settled) {
            // Stopped before it ran, with no action that told the engine: the engine waits paused.
            if (control.stopAction == null) engineDownloads[taskId]?.pause()
            if (status == BrowserDownloadStatus.QUEUED ||
                status == BrowserDownloadStatus.CONNECTING ||
                status == BrowserDownloadStatus.DOWNLOADING
            ) {
                when (control.stopAction) {
                    BrowserDownloadAction.CANCEL ->
                        mutateTask(taskId, eventStatus = "canceled") { task ->
                            task.status = BrowserDownloadStatus.CANCELED
                            task.speedBytesPerSecond = 0L
                            task.errorMessage = null
                        }
                    BrowserDownloadAction.DELETE_RECORD, BrowserDownloadAction.DELETE_WITH_FILE -> Unit
                    else ->
                        mutateTask(taskId, eventStatus = "paused") { task ->
                            task.status = BrowserDownloadStatus.PAUSED
                            task.speedBytesPerSecond = 0L
                            task.errorMessage = null
                        }
                }
            }
            return
        }
        // An action that came while it finished (after it recorded how it ended) is applied now.
        if (taskId in pendingDeletes) return
        when (control.stopAction) {
            null, BrowserDownloadAction.RESUME, BrowserDownloadAction.RETRY ->
                if (status == BrowserDownloadStatus.QUEUED && !storageUnavailable) startWorker(taskId)
            BrowserDownloadAction.PAUSE ->
                if (status == BrowserDownloadStatus.QUEUED) {
                    mutateTask(taskId, eventStatus = "paused") { task ->
                        task.status = BrowserDownloadStatus.PAUSED
                        task.speedBytesPerSecond = 0L
                    }
                }
            BrowserDownloadAction.CANCEL ->
                if (status != BrowserDownloadStatus.COMPLETED && status != BrowserDownloadStatus.CANCELED) {
                    mutateTask(taskId, eventStatus = "canceled") { task ->
                        task.status = BrowserDownloadStatus.CANCELED
                        task.speedBytesPerSecond = 0L
                        task.errorMessage = null
                    }
                }
            BrowserDownloadAction.DELETE_RECORD, BrowserDownloadAction.DELETE_WITH_FILE -> Unit
        }
    }

    private suspend fun runInlineTask(taskId: String) {
        val payload = inlinePayloads[taskId]?.bytes
        if (payload == null) {
            mutateTask(taskId, eventStatus = "failed") { task ->
                task.status = BrowserDownloadStatus.FAILED
                task.errorMessage = "Inline download payload is no longer available."
                task.speedBytesPerSecond = 0L
            }
            return
        }
        updateTaskStatus(taskId, BrowserDownloadStatus.CONNECTING)
        updateTaskStatus(taskId, BrowserDownloadStatus.DOWNLOADING)
        try {
            val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
            val segment = task.segments.firstOrNull()
                ?: throw IllegalStateException("Inline download segment is missing.")
            val partFile = File(segment.tempPath)
            partFile.parentFile?.mkdirs()
            FileOutputStream(partFile, false).use { output ->
                output.write(payload)
                output.flush()
            }
            currentCoroutineContext().ensureActive()
            mutateTask(taskId, forcePersist = false, forceUi = false) { current ->
                current.downloadedBytes = payload.size.toLong()
                current.totalBytes = payload.size.toLong()
            }
            mergeCompletedTask(taskId)
            // Kept until the file is saved: a failed save can still be retried.
            inlinePayloads.remove(taskId)
        } catch (cancelled: CancellationException) {
            handleTaskCancellation(taskId, cancelled)
        } catch (error: Throwable) {
            handleTaskError(taskId, error)
        }
    }

    /**
     * Follows a download the engine writes itself to the task's part file, then saves it as the
     * others. Pausing, resuming, canceling and deleting tell the engine themselves; a worker
     * stopped for any other reason pauses it.
     */
    private suspend fun runEngineTask(taskId: String) {
        val download = engineDownloads[taskId]
        if (download == null) {
            engineNamed.remove(taskId)
            // Canceled or deleted meanwhile: that action records how it ended.
            if (activeControls[taskId]?.stopAction != null) return
            // Failed when the storage went, with that reason: kept.
            if (storageUnavailable || synchronized(tasks) { tasks[taskId]?.status } == BrowserDownloadStatus.FAILED) return
            mutateTask(taskId, eventStatus = "failed") { task ->
                task.status = BrowserDownloadStatus.FAILED
                task.errorMessage = "The page's download is no longer available; download it from the page again."
                task.speedBytesPerSecond = 0L
            }
            return
        }
        // Stopped before it started: the stop says how it ended.
        currentCoroutineContext().ensureActive()
        settleDestination(taskId)
        engineNamed.remove(taskId)?.let { named -> synchronized(tasks) { tasks[taskId]?.fileName }?.let(named) }
        // With the check, under the lock a storage failure takes: it never shows downloading after it failed.
        val workerContext = currentCoroutineContext()
        synchronized(persistenceLock) {
            workerContext.ensureActive()
            updateTaskStatus(taskId, BrowserDownloadStatus.DOWNLOADING)
        }
        try {
            val last = download.progress
                .onEach { progress ->
                    mutateTask(taskId, forcePersist = false, forceUi = false) { task ->
                        if (progress.totalBytes > 0L) task.totalBytes = progress.totalBytes
                        task.downloadedBytes = progress.receivedBytes
                        task.speedBytesPerSecond = progress.bytesPerSecond
                    }
                }
                .first { it.ended }
            // Who ends it is decided under the actions' lock: an action already under way (stopped,
            // or its handle taken) decides; otherwise this worker takes the handle and no action
            // reaches the engine's download again.
            val context = currentCoroutineContext()
            synchronized(persistenceLock) {
                context.ensureActive()
                if (activeControls[taskId]?.stopAction != null || !dropEngine(taskId, download)) {
                    throw CancellationException("stopped as it ended")
                }
            }
            last.error?.let { error ->
                // It cannot go on (an ended download is not resumed): what the engine wrote is no use.
                discardEnginePart(taskId)
                throw IllegalStateException(error)
            }
            updateTaskSpeed(taskId, 0L)
            mergeCompletedTask(taskId)
        } catch (cancelled: CancellationException) {
            val stop = activeControls[taskId]?.stopAction
            when {
                // Nothing can record or save it now: it ends here, with what the engine wrote.
                storageUnavailable -> {
                    synchronized(persistenceLock) { releaseEngine(taskId) }
                    discardEnginePart(taskId)
                    // Already failed when the storage went (see [writeState]).
                    if (synchronized(tasks) { tasks[taskId]?.status } != BrowserDownloadStatus.FAILED) failTask(taskId, cancelled)
                }
                stop == null -> {
                    download.pause()
                    handleTaskCancellation(taskId, cancelled)
                }
                else -> {
                    handleTaskCancellation(taskId, cancelled)
                    // Canceled: whatever the engine wrote is not wanted, finished or not (the engine
                    // may finish the file after the page closed without saying so).
                    if (stop == BrowserDownloadAction.CANCEL) discardEnginePart(taskId)
                }
            }
        } catch (error: Throwable) {
            handleTaskError(taskId, error)
        }
    }

    /** The part file of an engine download that will not be saved. */
    private fun discardEnginePart(taskId: String) {
        val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        if (task.status != BrowserDownloadStatus.COMPLETED) clearTemporaryArtifacts(task)
    }

    private suspend fun runHttpTask(taskId: String) {
        updateTaskStatus(taskId, BrowserDownloadStatus.CONNECTING)
        val originalTask = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        try {
            val source = originalTask.sourceUrl.orEmpty()
            val probe = HttpMultiPartDownloader.probeDownload(
                source,
                // The first request too goes out with the cleaned headers (a Referer without the
                // page's query or fragment): records saved before carry the page address whole.
                browserRedirectHeaders(source, originalTask.headers, source),
                redirectHeaders = { hop -> browserRedirectHeaders(source, originalTask.headers, hop) },
            )
            currentCoroutineContext().ensureActive()
            val supportsResume = probe.acceptRanges && probe.contentLength > 0L
            configureTaskSegments(taskId, probe.contentLength, supportsResume)
            initializeDownloadedBytes(taskId)
            updateTaskStatus(taskId, BrowserDownloadStatus.DOWNLOADING)

            val speedLock = Any()
            var bytesAtLastSample = currentDownloadedBytes(taskId)
            var sampledAt = System.currentTimeMillis()
            val onChunk: (Int) -> Unit = { chunkBytes ->
                incrementDownloadedBytes(taskId, chunkBytes.toLong())
                val now = System.currentTimeMillis()
                synchronized(speedLock) {
                    if (now - sampledAt >= 500L) {
                        val downloadedNow = currentDownloadedBytes(taskId)
                        val delta = max(0L, downloadedNow - bytesAtLastSample)
                        val speed = (delta * 1000L) / max(1L, now - sampledAt)
                        updateTaskSpeed(taskId, speed)
                        bytesAtLastSample = downloadedNow
                        sampledAt = now
                    }
                }
            }

            val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
            if (task.supportsResume && task.segments.size > 1) {
                coroutineScope {
                    task.segments.map { segment ->
                        async(Dispatchers.IO) {
                            downloadSegment(taskId, task, segment, onChunk)
                        }
                    }.awaitAll()
                }
            } else {
                downloadSegment(taskId, task, task.segments.first(), onChunk)
            }

            currentCoroutineContext().ensureActive()
            updateTaskSpeed(taskId, 0L)
            mergeCompletedTask(taskId)
        } catch (cancelled: CancellationException) {
            handleTaskCancellation(taskId, cancelled)
        } catch (error: Throwable) {
            handleTaskError(taskId, error)
        }
    }

    private suspend fun downloadSegment(
        taskId: String,
        task: BrowserDownloadTaskRecord,
        segment: BrowserDownloadSegmentRecord,
        onChunk: (Int) -> Unit
    ) {
        val currentTask = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        val segmentFile = File(segment.tempPath)
        val expectedLength = segment.expectedLength()
        val existingBytes =
            if (segmentFile.exists()) {
                if (expectedLength > 0L) {
                    segmentFile.length().coerceAtMost(expectedLength)
                } else {
                    segmentFile.length()
                }
            } else {
                0L
            }

        if (expectedLength > 0L && existingBytes >= expectedLength) {
            return
        }

        if (!currentTask.supportsResume && segmentFile.exists()) {
            segmentFile.delete()
        }

        val startInclusive =
            if (currentTask.supportsResume) {
                segment.startInclusive + existingBytes
            } else {
                segment.startInclusive
            }
        val append = currentTask.supportsResume && existingBytes > 0L
        val endInclusive = segment.endInclusive.takeIf { it >= 0L }
        val coroutineContext = currentCoroutineContext()

        HttpMultiPartDownloader.downloadSegment(
            url = task.sourceUrl.orEmpty(),
            dest = segmentFile,
            headers = browserRedirectHeaders(task.sourceUrl.orEmpty(), task.headers, task.sourceUrl.orEmpty()),
            startInclusive = startInclusive,
            endInclusive = endInclusive,
            append = append,
            onChunk = onChunk,
            isCancelled = {
                activeControls[taskId]?.stopAction != null || !coroutineContext.isActive
            },
            redirectHeaders = { hop -> browserRedirectHeaders(task.sourceUrl.orEmpty(), task.headers, hop) },
        )
    }

    private fun configureTaskSegments(taskId: String, totalBytes: Long, supportsResume: Boolean) {
        mutateTask(taskId, forcePersist = true, forceUi = true) { task ->
            task.totalBytes = totalBytes
            task.supportsResume = supportsResume
            task.errorMessage = null
            task.completedAt = null
            val destination = File(task.destinationPath)
            if (!supportsResume || totalBytes <= 0L) {
                task.segments.clear()
                task.segments +=
                    BrowserDownloadSegmentRecord(
                        index = 0,
                        startInclusive = 0L,
                        endInclusive = -1L,
                        tempPath = buildSinglePartPath(destination, task.id).absolutePath
                    )
                task.threadCount = 1
                return@mutateTask
            }

            val currentByIndex = task.segments.associateBy { it.index }
            task.segments.clear()
            HttpMultiPartDownloader.buildSegmentPlan(totalBytes, DEFAULT_BROWSER_DOWNLOAD_THREADS).forEach { plan ->
                task.segments +=
                    BrowserDownloadSegmentRecord(
                        index = plan.index,
                        startInclusive = plan.startInclusive,
                        endInclusive = plan.endInclusive,
                        tempPath =
                            currentByIndex[plan.index]?.tempPath
                                ?: buildSegmentPartPath(destination, task.id, plan.index).absolutePath
                    )
            }
            task.threadCount = task.segments.size
        }
    }

    private fun initializeDownloadedBytes(taskId: String) {
        mutateTask(taskId, forcePersist = false, forceUi = false) { task ->
            task.downloadedBytes = computeDownloadedBytes(task)
        }
    }

    private fun currentDownloadedBytes(taskId: String): Long =
        synchronized(tasks) {
            tasks[taskId]?.downloadedBytes ?: 0L
        }

    private fun incrementDownloadedBytes(taskId: String, delta: Long) {
        mutateTask(taskId, forcePersist = false, forceUi = false) { task ->
            task.downloadedBytes += delta
        }
    }

    private fun updateTaskSpeed(taskId: String, speedBytesPerSecond: Long) {
        mutateTask(taskId, forcePersist = false, forceUi = true) { task ->
            task.speedBytesPerSecond = speedBytesPerSecond
        }
    }

    private fun updateTaskStatus(taskId: String, status: BrowserDownloadStatus) {
        mutateTask(taskId, forcePersist = true, forceUi = true, eventStatus = status.wireName) { task ->
            task.status = status
            task.errorMessage = null
            task.speedBytesPerSecond = 0L
        }
    }

    private fun mergeCompletedTask(taskId: String) {
        if (storageUnavailable) throw CancellationException("Download storage unavailable")
        val before = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: return
        val parts = before.segments.sortedBy { it.index }.map { File(it.tempPath) }
        parts.firstOrNull { !it.exists() }?.let {
            throw IllegalStateException("Download part file is missing for ${before.fileName}")
        }
        // Only a file this download created itself is ever written to: anything already at the name
        // (saved by another app or download meanwhile) is kept and the next free name is taken.
        val destinationFile = claimDestination(taskId)
        val task = synchronized(tasks) { tasks[taskId]?.snapshot() } ?: before
        try {
            if (parts.size == 1) {
                // Replaces only the empty placeholder claimed above.
                if (!parts[0].renameTo(destinationFile)) {
                    parts[0].copyTo(destinationFile, overwrite = true)
                    parts[0].delete()
                }
            } else {
                FileOutputStream(destinationFile, false).use { output ->
                    parts.forEach { part -> part.inputStream().use { input -> input.copyTo(output) } }
                    output.flush()
                }
                parts.forEach { it.delete() }
            }
        } catch (error: Throwable) {
            if (parts.all { it.exists() }) destinationFile.delete()
            throw error
        }
        mutateTask(taskId, eventStatus = "completed") { current ->
            current.status = BrowserDownloadStatus.COMPLETED
            current.completedAt = System.currentTimeMillis()
            current.errorMessage = null
            current.speedBytesPerSecond = 0L
            current.downloadedBytes =
                if (current.totalBytes > 0L) {
                    current.totalBytes
                } else {
                    destinationFile.length()
                }
        }
        // The file is saved: showing it in the gallery or file apps failing does not undo that.
        runCatching {
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(destinationFile.absolutePath),
                task.mimeType?.let { arrayOf(it) },
                null
            )
        }.onFailure { AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Media scan failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Creates the destination file (exclusive create) so no one else can take the name in between:
     * the planned name when it is still free, the next free one otherwise.
     */
    private fun claimDestination(taskId: String): File {
        repeat(64) {
            val candidate =
                synchronized(tasks) {
                    val current = tasks[taskId] ?: throw CancellationException("Download removed")
                    val planned = File(current.destinationPath)
                    val pick = if (planned.exists()) reserveDestination(current.fileName) else planned
                    current.destinationPath = pick.absolutePath
                    current.fileName = pick.name
                    pick
                }
            candidate.parentFile?.mkdirs()
            if (runCatching { candidate.createNewFile() }.getOrDefault(false)) return candidate
        }
        throw java.io.IOException("No free file name in Downloads for this download")
    }

    private fun failTask(taskId: String, error: Throwable) {
        AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Browser download failed: ${error.message}")
        mutateTask(taskId, eventStatus = "failed") { task ->
            task.status = BrowserDownloadStatus.FAILED
            task.errorMessage = error.message ?: error::class.java.simpleName
            task.speedBytesPerSecond = 0L
        }
    }

    private suspend fun handleTaskError(taskId: String, error: Throwable) {
        if (error is CancellationException) {
            handleTaskCancellation(taskId, error)
            return
        }

        if (activeControls[taskId]?.stopAction != null && !currentCoroutineContext().isActive) {
            val cancellation = CancellationException(error.message ?: "Download cancelled")
            cancellation.initCause(error)
            handleTaskCancellation(taskId, cancellation)
            return
        }

        failTask(taskId, error)
    }

    private fun handleTaskCancellation(taskId: String, error: CancellationException) {
        when (activeControls[taskId]?.stopAction) {
            BrowserDownloadAction.PAUSE ->
                mutateTask(taskId, eventStatus = "paused") { task ->
                    task.status = BrowserDownloadStatus.PAUSED
                    task.errorMessage = null
                    task.speedBytesPerSecond = 0L
                }

            BrowserDownloadAction.CANCEL ->
                mutateTask(taskId, eventStatus = "canceled") { task ->
                    task.status = BrowserDownloadStatus.CANCELED
                    task.errorMessage = null
                    task.speedBytesPerSecond = 0L
                }

            BrowserDownloadAction.DELETE_RECORD,
            BrowserDownloadAction.DELETE_WITH_FILE -> Unit
            BrowserDownloadAction.RESUME,
            BrowserDownloadAction.RETRY -> Unit
            null -> failTask(taskId, error)
        }
    }

    private fun deleteTaskArtifacts(taskId: String, deleteFile: Boolean) {
        // Same lock as starting workers: none starts for it while it goes, and one still there stops.
        synchronized(persistenceLock) {
            activeControls[taskId]?.let { control ->
                control.stopAction = if (deleteFile) BrowserDownloadAction.DELETE_WITH_FILE else BrowserDownloadAction.DELETE_RECORD
                control.job.cancel(CancellationException("delete requested"))
            }
            val task = synchronized(tasks) { tasks[taskId]?.snapshot() }
            if (task == null) {
                pendingDeletes.remove(taskId)
                return
            }
            if (deleteFile) {
                clearTaskFiles(task, includeDestinationFile = true)
            } else if (task.type == DOWNLOAD_TYPE_BROWSER && task.status != BrowserDownloadStatus.COMPLETED) {
                // The engine's unfinished file belongs to no one once its record goes. Deleted off the
                // caller's thread (often the main one): nothing else uses it now.
                val parts = task.segments.map { it.tempPath }
                scope.launch { parts.forEach { runCatching { File(it).delete() } } }
            }
            synchronized(tasks) {
                tasks.remove(taskId)
            }
            awaitingStart.remove(taskId)
            pendingDeletes.remove(taskId)
        }
        inlinePayloads.remove(taskId)
        synchronized(persistenceLock) { releaseEngine(taskId) }
        persistState(force = true)
        dispatchUiRefresh(force = true)
    }

    private fun clearTemporaryArtifacts(task: BrowserDownloadTaskRecord) {
        clearTaskFiles(task, includeDestinationFile = false)
    }

    /**
     * Part files are always this download's own. The destination is only once the download
     * finished: before that the name is merely planned, and a file there belongs to someone else.
     */
    private fun clearTaskFiles(task: BrowserDownloadTaskRecord, includeDestinationFile: Boolean) {
        task.segments.forEach { segment ->
            runCatching { File(segment.tempPath).delete() }
        }
        if (includeDestinationFile && task.status == BrowserDownloadStatus.COMPLETED) {
            runCatching { File(task.destinationPath).delete() }
        }
    }

    private fun computeDownloadedBytes(task: BrowserDownloadTaskRecord): Long =
        task.segments.sumOf { segment ->
            val file = File(segment.tempPath)
            if (!file.exists()) {
                0L
            } else {
                val expected = segment.expectedLength()
                if (expected > 0L) {
                    file.length().coerceAtMost(expected)
                } else {
                    file.length()
                }
            }
        }

    private fun resetSegmentsForRestart(task: BrowserDownloadTaskRecord) {
        // The engine goes on writing the file it was given.
        if (task.type == DOWNLOAD_TYPE_BROWSER) return
        val destination = File(task.destinationPath)
        if (task.type != DOWNLOAD_TYPE_HTTP) {
            task.segments.clear()
            task.segments +=
                BrowserDownloadSegmentRecord(
                    index = 0,
                    startInclusive = 0L,
                    endInclusive = task.totalBytes - 1L,
                    tempPath = buildSinglePartPath(destination, task.id).absolutePath
                )
            task.threadCount = 1
            return
        }
        if (!task.supportsResume) {
            task.segments.clear()
            task.segments +=
                BrowserDownloadSegmentRecord(
                    index = 0,
                    startInclusive = 0L,
                    endInclusive = -1L,
                    tempPath = buildSinglePartPath(destination, task.id).absolutePath
                )
            task.threadCount = 1
        }
    }

    private fun mutateTask(
        taskId: String,
        forcePersist: Boolean = true,
        forceUi: Boolean = true,
        eventStatus: String? = null,
        block: (BrowserDownloadTaskRecord) -> Unit
    ): BrowserDownloadTaskRecord? {
        val snapshot =
            synchronized(tasks) {
                tasks[taskId]?.let { task ->
                    block(task)
                    task.updatedAt = System.currentTimeMillis()
                    task.snapshot()
                }
            } ?: return null
        if (forcePersist) {
            persistState(force = false)
        }
        notifyTaskChanged(
            task = snapshot,
            event = eventStatus?.let { buildTaskEvent(snapshot, it) },
            forceUi = forceUi
        )
        return snapshot
    }

    private fun notifyTaskChanged(
        task: BrowserDownloadTaskRecord,
        event: WebDownloadEvent?,
        forceUi: Boolean
    ) {
        if (event != null) {
            lastEvents[task.profileName to task.browserTaskId] = System.currentTimeMillis() to event
            // One entry per Orbit task that ever downloaded: only the recent ones are kept.
            if (lastEvents.size > MAX_REMEMBERED_DOWNLOAD_EVENTS) {
                lastEvents.entries.minByOrNull { it.value.first }?.let { lastEvents.remove(it.key, it.value) }
            }
            taskListener?.invoke(task.snapshot(), event)
        }
        dispatchUiRefresh(
            force =
                forceUi ||
                    task.status == BrowserDownloadStatus.COMPLETED ||
                    task.status == BrowserDownloadStatus.FAILED
        )
        persistState(
            force =
                forceUi ||
                    task.status == BrowserDownloadStatus.COMPLETED ||
                    task.status == BrowserDownloadStatus.FAILED
        )
    }

    private fun dispatchUiRefresh(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUiDispatchAt < 250L) {
            return
        }
        lastUiDispatchAt = now
        rebuildProjection()
        uiRefreshListener?.invoke()
    }

    private fun rebuildProjection() {
        synchronized(tasks) {
                val ordered =
                    tasks.values.sortedWith(
                        compareByDescending<BrowserDownloadTaskRecord> { it.updatedAt }
                            .thenByDescending { it.createdAt }
                    )
                var activeCount = 0
                var failedCount = 0
                var latestCompletedAt = Long.MIN_VALUE
                var latestCompletedName: String? = null
                var downloadedSum = 0.0
                var totalSum = 0.0
                var hasProgressTask = false
                val uiItems = ArrayList<BrowserDownloadItem>(ordered.size)
                for (task in ordered) {
                    if (task.activeOrPending()) {
                        activeCount++
                        if (task.totalBytes > 0L) {
                            hasProgressTask = true
                            downloadedSum += task.downloadedBytes.toDouble()
                            totalSum += task.totalBytes.toDouble()
                        }
                    }
                    if (task.status == BrowserDownloadStatus.FAILED) {
                        failedCount++
                    }
                    val completedAt = task.completedAt
                    if (task.status == BrowserDownloadStatus.COMPLETED && completedAt != null && completedAt >= latestCompletedAt) {
                        latestCompletedAt = completedAt
                        latestCompletedName = task.fileName
                    }
                    uiItems.add(
                        BrowserDownloadItem(
                            id = task.id,
                            fileName = task.fileName,
                            status = task.status.wireName,
                            type = task.type,
                            progress = task.progressOrNull(),
                            downloadedBytes = task.downloadedBytes,
                            totalBytes = task.totalBytes,
                            speedBytesPerSecond = task.speedBytesPerSecond,
                            destinationPath = task.destinationPath,
                            errorMessage = task.errorMessage,
                            canPause = task.status == BrowserDownloadStatus.CONNECTING || task.status == BrowserDownloadStatus.DOWNLOADING,
                            canResume = canResume(task),
                            canCancel =
                                task.status == BrowserDownloadStatus.CONNECTING ||
                                    task.status == BrowserDownloadStatus.DOWNLOADING ||
                                    task.status == BrowserDownloadStatus.PAUSED,
                            canRetry = canRetry(task),
                            canDelete = true,
                            canDeleteFile = task.destinationPath.isNotBlank(),
                            canOpenFile = task.status == BrowserDownloadStatus.COMPLETED,
                            canOpenLocation = task.status == BrowserDownloadStatus.COMPLETED
                        )
                    )
                }
                val progress =
                    if (activeCount > 0 && hasProgressTask && totalSum > 0.0) {
                        (downloadedSum / totalSum).toFloat()
                    } else {
                        null
                    }
            cachedProjection =
                BrowserDownloadProjection(
                    summary =
                        BrowserDownloadSummary(
                            activeCount = activeCount,
                            failedCount = failedCount,
                            overallProgress = progress,
                            latestCompletedFileName = latestCompletedName
                        ),
                    uiState =
                        BrowserDownloadUiState(
                            tasks = uiItems,
                            storageUnavailable = storageUnavailable
                        )
                )
        }
    }

    private fun buildTaskEvent(task: BrowserDownloadTaskRecord, status: String): WebDownloadEvent =
        WebDownloadEvent(
            status = status,
            type = task.type,
            fileName = task.fileName,
            url = task.sourceUrl,
            mimeType = task.mimeType,
            // Only a finished file has its final path: before, the name may still move off one taken on disk.
            savedPath = task.destinationPath.takeIf { task.status == BrowserDownloadStatus.COMPLETED },
            downloadId = task.id,
            error = task.errorMessage
        )

    private fun checkStorage() {
        check(!storageUnavailable) { appContext.getString(R.string.web_session_download_storage_unavailable) }
    }

    private fun persistState(force: Boolean) {
        if (storageUnavailable) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistAt < 500L) {
            return
        }
        lastPersistAt = now
        if (!writeQueued.compareAndSet(false, true)) return
        runCatching {
            stateWriter.execute {
                // Cleared first: a change made while this write runs queues the next one.
                writeQueued.set(false)
                writeState()
            }
        }.onFailure { writeQueued.set(false) }
    }

    private fun writeState() {
        if (storageUnavailable) return
        // Copied under the lock, turned into JSON outside it: workers keep reporting progress meanwhile.
        val copies = synchronized(tasks) { tasks.values.map { it.snapshot() } }
        val payload = JSONArray().also { array -> copies.forEach { array.put(it.toJson()) } }
        runCatching {
            stateStore.write(payload.toString())
        }.onFailure {
            // Same lock as starting a worker: one started right now is either stopped here or refused.
            synchronized(persistenceLock) {
                storageUnavailable = true
                activeControls.forEach { (id, control) ->
                    // An engine download's worker ends it as failed (its catch sees the storage gone).
                    if (!engineDownloads.containsKey(id)) control.stopAction = BrowserDownloadAction.PAUSE
                    control.job.cancel(CancellationException("Download storage unavailable"))
                }
                // The engine's downloads end too: nothing could record or save them, and no action reaches
                // them now. All are failed here, also ones whose worker has not run yet (it would say paused).
                engineDownloads.keys.toList().forEach { id ->
                    releaseEngine(id)
                    mutateTask(id, eventStatus = "failed") { task ->
                        if (task.status != BrowserDownloadStatus.COMPLETED) {
                            task.status = BrowserDownloadStatus.FAILED
                            task.errorMessage = "Download storage unavailable"
                            task.speedBytesPerSecond = 0L
                        }
                    }
                }
            }
            AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Protected browser download storage unavailable")
            dispatchUiRefresh(force = true)
        }
    }

    private fun loadState() {
        runCatching {
            val raw = stateStore.read() ?: return@runCatching
            val array = JSONArray(raw)
            synchronized(tasks) {
                tasks.clear()
                for (index in 0 until array.length()) {
                    val task = BrowserDownloadTaskRecord.fromJson(array.getJSONObject(index))
                    tasks[task.id] = task
                }
            }
        }.onFailure {
            storageUnavailable = true
            AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Protected browser download storage unavailable")
        }
    }

    private fun normalizeRestoredTasks() {
        val now = System.currentTimeMillis()
        var changed = false
        synchronized(tasks) {
            tasks.values.forEach { task ->
                if (task.preparing && (task.activeOrPending() || task.status == BrowserDownloadStatus.PAUSED)) {
                    // Its cookies or data never arrived: resuming would ask without them. It stays
                    // marked, so resume and retry leave it alone. Canceled and failed ones keep their state.
                    task.status = BrowserDownloadStatus.FAILED
                    task.errorMessage = "The download was interrupted before it started; open the link again."
                    task.updatedAt = now
                    task.speedBytesPerSecond = 0L
                    changed = true
                    return@forEach
                }
                // A file the page handed over lives only in memory: one that had not finished is lost.
                // Canceled and failed ones keep their state and their own error.
                if (task.type != DOWNLOAD_TYPE_HTTP &&
                    (task.activeOrPending() || task.status == BrowserDownloadStatus.PAUSED)
                ) {
                    task.status = BrowserDownloadStatus.FAILED
                    task.errorMessage =
                        if (task.type == DOWNLOAD_TYPE_BROWSER) "The page's download stopped when the app closed; download it from the page again."
                        else "Inline download could not be resumed after app restart."
                    task.updatedAt = now
                    task.speedBytesPerSecond = 0L
                    changed = true
                    return@forEach
                }
                if (task.activeOrPending()) {
                    task.status = BrowserDownloadStatus.PAUSED
                    task.errorMessage = null
                    task.speedBytesPerSecond = 0L
                    task.updatedAt = now
                    task.downloadedBytes = computeDownloadedBytes(task)
                    changed = true
                }
            }
        }
        if (changed) {
            persistState(force = true)
        }
    }
}

internal data class BrowserDownloadSummary(
    val activeCount: Int = 0,
    val failedCount: Int = 0,
    val overallProgress: Float? = null,
    val latestCompletedFileName: String? = null
)

internal data class PendingExternalOpenRequest(
    val requestId: String,
    val intent: Intent,
    val title: String,
    val target: String,
    val createdAt: Long = System.currentTimeMillis()
)

internal fun StandardBrowserSessionTools.browserDownloadManager(): BrowserDownloadManager =
    BrowserDownloadManager.getInstance(context.applicationContext)

internal fun StandardBrowserSessionTools.initializeBrowserDownloadSupport(
    host: WebSessionBrowserHost? = null,
    manager: BrowserDownloadManager = browserDownloadManager()
) {
    manager.setTaskListener { task, event ->
        task.sessionId?.let { sessionId ->
            sessionById(sessionId)?.let { session ->
                session.lastDownloadEvent = event
                session.lastDownloadEventAt = System.currentTimeMillis()
            }
        }
    }
    manager.setUiRefreshListener {
        StandardBrowserSessionTools.mainHandler.post {
            if (host == null || StandardBrowserSessionTools.browserHost === host) {
                refreshSessionUiOnMain()
            }
        }
    }
}

internal fun StandardBrowserSessionTools.startBrowserManagedDownload(
    session: StandardBrowserSessionTools.WebSession,
    url: String,
    userAgent: String,
    contentDisposition: String?,
    mimeType: String?
) {
    val fileName = sanitizeFileName(android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType))
    // Read now: the tab may move on before the download starts.
    val pageUrl = session.currentUrl
    val onEngine = session.page is EngineBrowserPage
    // Recorded at once, so an AI click that started it gets its ID and finds it in the list; its
    // cookies are read off the main thread (the engine's cookie store answers only there), then it starts.
    val manager = browserDownloadManager()
    val prepared =
        runCatching {
            manager.prepareHttpDownload(
                sessionId = session.id,
                profileName = session.profileName,
                browserTaskId = session.browserTaskId,
                url = url,
                suggestedFileName = fileName,
                mimeType = cleanMimeType(mimeType),
            )
        }.getOrElse { error ->
            recordDownloadEvent(
                session,
                WebDownloadEvent(
                    status = "failed", type = DOWNLOAD_TYPE_HTTP, fileName = fileName, url = url,
                    mimeType = mimeType, error = error.message ?: "download_failed"
                )
            )
            showToast(context.getString(R.string.web_session_download_storage_unavailable))
            return
        }
    ioScope.launch {
        val started = runCatching {
            val headers = linkedMapOf<String, String>()
            if (userAgent.isNotBlank()) {
                headers["User-Agent"] = userAgent
            }
            BrowserProfiles.cookieFor(session.profileName, url, onEngine = onEngine)?.takeIf { it.isNotBlank() }?.let {
                headers["Cookie"] = it
            }
            downloadReferer(pageUrl, url)?.let { headers["Referer"] = it }
            manager.beginHttpDownload(prepared.id, headers)
        }.getOrElse { error ->
            manager.failPrepared(prepared.id, error.message ?: "download_failed")
            showToast(context.getString(R.string.web_session_download_storage_unavailable))
            return@launch
        }
        // Paused, canceled or deleted while its cookies were read: the list already says so.
        if (started) showToast(context.getString(com.ai.assistance.operit.R.string.download_started, manager.task(prepared.id)?.fileName ?: prepared.fileName))
    }
}

/**
 * A download only the engine can fetch ([EngineDownload]), listed with the others; the path the
 * engine is to write it to, or null when it could not be recorded.
 */
internal fun StandardBrowserSessionTools.startEngineManagedDownload(
    session: StandardBrowserSessionTools.WebSession,
    download: EngineDownload,
): String? {
    val fileName = download.suggestedName?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeFileName)
        ?: sanitizeFileName(android.webkit.URLUtil.guessFileName(download.url, null, download.mimeType))
    val manager = browserDownloadManager()
    val path = runCatching {
        manager.startEngineDownload(session.id, session.profileName, session.browserTaskId, download, fileName) { named ->
            showToast(context.getString(R.string.download_started, named))
        }
    }.getOrElse { error ->
        recordDownloadEvent(
            session,
            WebDownloadEvent(
                status = "failed", type = DOWNLOAD_TYPE_BROWSER, fileName = fileName, url = download.url,
                mimeType = download.mimeType, error = error.message ?: "download_failed"
            )
        )
        showToast(context.getString(R.string.web_session_download_storage_unavailable))
        return null
    } ?: return null
    return path
}

/**
 * The Referer a browser would send for a download from [pageUrl]: the whole address (without its
 * fragment) on the same site, only the site's origin to another one, nothing from https to http.
 * A page's private address and query never reach a file host.
 */
internal fun downloadReferer(pageUrl: String?, targetUrl: String): String? {
    val page = runCatching { java.net.URI(pageUrl?.trim().orEmpty()) }.getOrNull() ?: return null
    val target = runCatching { java.net.URI(targetUrl.trim()) }.getOrNull() ?: return null
    val origin = webOrigin(page) ?: return null
    if (page.scheme.equals("https", ignoreCase = true) && target.scheme.equals("http", ignoreCase = true)) return null
    if (webOrigin(target) != origin) return "$origin/"
    // No user name or password, no fragment.
    return origin + (page.rawPath?.ifBlank { "/" } ?: "/") + (page.rawQuery?.let { "?$it" } ?: "")
}

/** "https://host" or "http://host:8080": scheme and host in lower case, the default port left out. */
private fun webOrigin(uri: java.net.URI): String? {
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val port = uri.port.takeIf { it > 0 && !(scheme == "https" && it == 443) && !(scheme == "http" && it == 80) }
    return "$scheme://$host" + (port?.let { ":$it" } ?: "")
}

/**
 * The headers a browser download sends after a redirect to [hopUrl]: unchanged on the download's own
 * site; on another one without the cookies or authorization meant for the first, and with only the
 * referrer [downloadReferer] allows there.
 */
internal fun browserRedirectHeaders(sourceUrl: String, headers: Map<String, String>, hopUrl: String): Map<String, String> {
    val source = runCatching { java.net.URI(sourceUrl.trim()) }.getOrNull()?.let(::webOrigin)
    val hop = runCatching { java.net.URI(hopUrl.trim()) }.getOrNull()?.let(::webOrigin)
    val sameSite = source != null && source == hop
    val referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
    val result = LinkedHashMap<String, String>()
    headers.forEach { (name, value) ->
        val dropped =
            name.equals("Referer", ignoreCase = true) ||
                (!sameSite && (name.equals("Cookie", ignoreCase = true) || name.equals("Authorization", ignoreCase = true)))
        if (!dropped) result[name] = value
    }
    referer?.let { downloadReferer(it, hopUrl) }?.let { result["Referer"] = it }
    return result
}

internal fun StandardBrowserSessionTools.startInlineManagedDownload(
    session: StandardBrowserSessionTools.WebSession,
    type: String,
    base64Data: String,
    fileName: String,
    mimeType: String,
    sourceUrl: String? = null
) {
    // Recorded at once (the AI gets its ID); decoding a large file stays off the main thread.
    val normalizedMimeType = cleanMimeType(mimeType) ?: guessMimeTypeFromDataUrl(base64Data.take(1_024))
    val resolvedFileName = resolveInlineDownloadFileName(fileName, normalizedMimeType)
    val manager = browserDownloadManager()
    val prepared =
        runCatching {
            manager.prepareInlineDownload(
                sessionId = session.id,
                profileName = session.profileName,
                browserTaskId = session.browserTaskId,
                type = type,
                suggestedFileName = resolvedFileName,
                mimeType = normalizedMimeType,
                sourceUrl = sourceUrl,
            )
        }.getOrElse { error ->
            recordDownloadEvent(
                session,
                WebDownloadEvent(
                    status = "failed", type = type, fileName = resolvedFileName, mimeType = normalizedMimeType,
                    error = error.message ?: "inline_download_failed"
                )
            )
            showToast(context.getString(R.string.download_failed, error.message ?: resolvedFileName))
            return
        }
    ioScope.launch {
        val started = runCatching {
            manager.beginInlineDownload(prepared.id, decodeInlineDownloadBytes(base64Data))
        }.getOrElse { error ->
            AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Inline download could not start: ${error.javaClass.simpleName}")
            manager.failPrepared(prepared.id, error.message ?: "inline_download_failed")
            showToast(context.getString(R.string.download_failed, error.message ?: prepared.fileName))
            return@launch
        }
        if (started) showToast(context.getString(com.ai.assistance.operit.R.string.download_started, manager.task(prepared.id)?.fileName ?: prepared.fileName))
    }
}

internal data class BrowserDownloadProjection(
    val summary: BrowserDownloadSummary,
    val uiState: BrowserDownloadUiState
)

private val EMPTY_BROWSER_DOWNLOAD_PROJECTION =
    BrowserDownloadProjection(
        summary = BrowserDownloadSummary(),
        uiState = BrowserDownloadUiState()
    )

internal fun StandardBrowserSessionTools.buildBrowserDownloadProjection(): BrowserDownloadProjection =
    BrowserDownloadManager.getInstanceOrNull()?.cachedProjection() ?: EMPTY_BROWSER_DOWNLOAD_PROJECTION

internal fun StandardBrowserSessionTools.buildBrowserDownloadSummary(): BrowserDownloadSummary =
    buildBrowserDownloadProjection().summary

internal fun StandardBrowserSessionTools.buildBrowserDownloadUiState(): BrowserDownloadUiState =
    buildBrowserDownloadProjection().uiState

internal fun StandardBrowserSessionTools.renderManagedDownloads(
    session: StandardBrowserSessionTools.WebSession,
    marker: Long,
    includeAll: Boolean = false
): String? = browserDownloadManager().renderDownloads(BrowserDownloadOwner.of(session), marker, includeAll)

/**
 * Latest download event of one owner (login profile and Orbit task): managed downloads plus
 * downloads that failed before they could start, which are only recorded on their tab.
 */
internal fun StandardBrowserSessionTools.latestProfileDownloadEventAt(owner: BrowserDownloadOwner): Long {
    val tabLatest =
        StandardBrowserSessionTools.sessions.values
            .filter { owner.ownsEventOf(it.profileName, it.browserTaskId) }
            .maxOfOrNull { it.lastDownloadEventAt } ?: 0L
    return maxOf(browserDownloadManager().latestEventAt(owner), tabLatest)
}

internal fun StandardBrowserSessionTools.latestProfileDownloadEventAfter(
    marker: Long,
    owner: BrowserDownloadOwner
): WebDownloadEvent? {
    val managed = browserDownloadManager().latestEventAfter(marker, owner)
    val tab =
        StandardBrowserSessionTools.sessions.values
            .filter { owner.ownsEventOf(it.profileName, it.browserTaskId) && it.lastDownloadEventAt > marker }
            .maxByOrNull { it.lastDownloadEventAt }
            ?.let { session -> session.lastDownloadEvent?.let { session.lastDownloadEventAt to it } }
    return listOfNotNull(managed, tab).maxByOrNull { it.first }?.second
}

internal fun StandardBrowserSessionTools.performBrowserDownloadAction(
    taskId: String,
    action: BrowserDownloadAction
) {
    runCatching { browserDownloadManager().performAction(taskId, action) }.onFailure {
        showToast(context.getString(R.string.web_session_download_storage_unavailable))
    }
}

internal fun StandardBrowserSessionTools.performBrowserDownloadDelete(
    taskId: String,
    deleteFile: Boolean
) {
    performBrowserDownloadAction(
        taskId,
        if (deleteFile) BrowserDownloadAction.DELETE_WITH_FILE else BrowserDownloadAction.DELETE_RECORD
    )
}

internal fun StandardBrowserSessionTools.openDownloadedFile(taskId: String): Boolean {
    val task = browserDownloadManager().snapshotTasks().firstOrNull { it.id == taskId } ?: return false
    val file = File(task.destinationPath)
    if (!file.exists()) {
        return false
    }
    val uri =
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    val mimeType =
        task.mimeType
            ?: MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
            ?: "application/octet-stream"
    val intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    return launchBrowserExternalIntent(intent)
}

internal fun StandardBrowserSessionTools.openDownloadLocation(taskId: String? = null): Boolean {
    if (taskId != null && browserDownloadManager().snapshotTasks().none { task -> task.id == taskId }) {
        return false
    }
    val intent =
        Intent("android.intent.action.VIEW_DOWNLOADS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return launchBrowserExternalIntent(intent)
}

internal fun StandardBrowserSessionTools.launchBrowserExternalIntent(intent: Intent): Boolean {
    val currentActivity = ActivityLifecycleManager.getCurrentActivity()
    return try {
        if (currentActivity != null && !currentActivity.isFinishing && !currentActivity.isDestroyed) {
            currentActivity.startActivity(Intent(intent))
        } else {
            context.applicationContext.startActivity(
                Intent(intent).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
        true
    } catch (e: ActivityNotFoundException) {
        AppLogger.w(DOWNLOAD_SUPPORT_TAG, "No activity found for browser intent: ${e.message}")
        false
    } catch (e: Exception) {
        AppLogger.w(DOWNLOAD_SUPPORT_TAG, "Failed to launch browser intent: ${e.message}")
        false
    }
}

/** The first free name for [suggestedFileName]: not [reserved], and (with [checkDisk]) not on disk. */
private fun resolveUniqueDestinationFile(suggestedFileName: String, reserved: Set<String>, checkDisk: Boolean = true): File {
    val downloadsDir =
        if (checkDisk) publicDownloadsDirectory() else Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val sanitized = suggestedFileName.trim().ifBlank { "download" }
    val dotIndex = sanitized.lastIndexOf('.')
    val base = if (dotIndex > 0) sanitized.substring(0, dotIndex) else sanitized
    val ext = if (dotIndex > 0) sanitized.substring(dotIndex) else ""
    var candidate = File(downloadsDir, sanitized)
    var index = 1
    while (candidate.absolutePath in reserved || (checkDisk && takenOnDisk(candidate))) {
        candidate = File(downloadsDir, "$base ($index)$ext")
        index += 1
    }
    return candidate
}

private fun takenOnDisk(file: File): Boolean =
    file.exists() || File(file.absolutePath + ".part").exists() || File(file.absolutePath + ".part.0").exists()

private fun publicDownloadsDirectory(): File =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply {
        if (!exists()) {
            mkdirs()
        }
    }

// The download's own ID in its part files: two downloads never write the same part.
private fun buildSinglePartPath(destination: File, taskId: String): File =
    File(destination.parentFile, "${destination.name}.${taskId.take(8)}.part")

private fun buildSegmentPartPath(destination: File, taskId: String, index: Int): File =
    File(destination.parentFile, "${destination.name}.${taskId.take(8)}.part.$index")

private fun decodeInlineDownloadBytes(rawData: String): ByteArray {
    if (rawData.startsWith("data:", ignoreCase = true)) {
        val metadata = rawData.substringBefore(',', "")
        val payload = rawData.substringAfter(',', "")
        return if (metadata.contains(";base64", ignoreCase = true)) {
            android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
        } else {
            android.net.Uri.decode(payload).toByteArray(Charsets.UTF_8)
        }
    }
    return android.util.Base64.decode(rawData.substringAfter(',', rawData), android.util.Base64.DEFAULT)
}

private fun BrowserDownloadTaskRecord.progressOrNull(): Float? =
    if (totalBytes > 0L) {
        (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    } else {
        null
    }

private fun formatTaskProgress(task: BrowserDownloadTaskRecord): String {
    val progressText =
        task.progressOrNull()?.let {
            "${(it * 100f).toInt()}%"
        } ?: "Unknown"
    val sizeText =
        if (task.totalBytes > 0L) {
            "${formatBytes(task.downloadedBytes)} / ${formatBytes(task.totalBytes)}"
        } else {
            formatBytes(task.downloadedBytes)
        }
    return "$progressText ($sizeText)"
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) {
        return "$bytes B"
    }
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIndex = -1
    while (value >= 1024.0 && unitIndex + 1 < units.lastIndex) {
        value /= 1024.0
        unitIndex += 1
    }
    return String.format(Locale.US, "%.1f %s", value, units[max(0, unitIndex)])
}

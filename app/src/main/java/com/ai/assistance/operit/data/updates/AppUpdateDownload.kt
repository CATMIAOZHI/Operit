package com.ai.assistance.operit.data.updates

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.core.content.pm.PackageInfoCompat
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.GithubReleaseUtil
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The download of a new version. It belongs to the app, not to a page: once started it goes on
 * wherever the user is, held by [AppUpdateService]. What was downloaded is kept until it is
 * installed, also when the app is closed meanwhile.
 */
@MainThread
internal object AppUpdateDownload {
    enum class Phase { CHECKING, SELECTING_SOURCE, DOWNLOADING_META, DOWNLOADING, APPLYING, VERIFYING, READY, FAILED }

    data class State(
        val phase: Phase,
        /** What is being done, or why it failed. Empty while [CHECKING][Phase.CHECKING] and once it is downloaded. */
        val message: String,
        /** Empty while it is not known yet. */
        val version: String = "",
        val readBytes: Long = 0,
        val totalBytes: Long? = null,
        /** Null while nothing comes. */
        val bytesPerSecond: Long? = 0,
        val mirrors: Map<String, PatchUpdateInstaller.MirrorProbeSummary> = emptyMap(),
        val mirrorsTried: Int = 0,
        val mirrorsTotal: Int = 0,
        val chainScanned: Int = 0,
        val chainTotal: Int = 0,
    ) {
        val running: Boolean get() = phase != Phase.READY && phase != Phase.FAILED
        val percent: Int? get() = totalBytes?.takeIf { it > 0 }?.let { (readBytes * 100 / it).toInt().coerceIn(0, 100) }
    }

    /** A downloaded version, waiting to be installed. [checked]: by [isUpdate], since the app was started. */
    private class Ready(val version: String, val apk: File, var checked: Boolean)

    private class WrongApkException : Exception()
    private class CheckException(message: String) : Exception(message)

    private const val TAG = "AppUpdateDownload"
    private const val PREFS = "app_update_download"
    private const val READY_VERSION = "version"
    private const val READY_APK = "apk"
    /** The version that was installed when it was downloaded. */
    private const val READY_ON = "on"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var opening: Job? = null
    /** Held by whatever works on the downloaded files, until it has cleaned up after itself. */
    private val files = Mutex()
    private var ready: Ready? = null
    /** What was tried last, for [retry]. */
    private var tried: UpdateStatus? = null

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    /** The user is looking at the progress: how it ends is shown there, without a notification. */
    var watched = false

    private fun seen() = watched && ActivityLifecycleManager.getCurrentActivity() != null

    /** At start: finds what was downloaded before, or clears away what is installed by now. */
    fun restore(context: Context) {
        val app = context.applicationContext
        scope.launch {
            files.withLock { if (_state.value == null && load(app) == null && _state.value == null) discard(app) }
        }
    }

    /**
     * A check has ended. What was downloaded, or failed to, goes when it is no longer the version to
     * get. A download still running goes on when there is something newer by now: it was asked for,
     * and can be installed. It ends when all there is is older, because the user left the channel it
     * came from.
     */
    fun onChecked(context: Context, found: UpdateStatus) {
        val app = context.applicationContext
        if (tried?.version?.let { found.replaces(it) } == true) tried = null
        val now = _state.value ?: return
        if (now.running) {
            val older = found is UpdateStatus.UpToDate ||
                found.version?.let { UpdateManager.compareVersions(it, now.version) < 0 } == true
            if (now.version.isNotEmpty() && older) cancel(app)
        } else if (found.replaces(now.version)) {
            val kept = ready != null
            forget(app)
            // A download that began meanwhile clears them away itself.
            if (kept) scope.launch { files.withLock { if (_state.value == null) withContext(Dispatchers.IO) { drop(app) } } }
        }
    }

    /** Downloads [update] from [source]: a mirror's name for a patch, an address for a whole APK. Null takes the fastest. */
    fun start(context: Context, update: UpdateStatus, source: String? = null) {
        val app = context.applicationContext
        run(app, starting(app, update, source), update) { download(app, update, source) }
    }

    /**
     * Gets the newest version without asking anything. [version] is the one the user was offered.
     * Unless the user is looking at the progress, says that it goes on by itself.
     */
    fun startLatest(context: Context, version: String? = null) {
        val app = context.applicationContext
        if (_state.value?.running == true) return
        val updates = UpdateManager.getInstance(app)
        val known = updates.updateStatus.value?.takeIf { it.version != null }
        val newest = known?.version ?: version
        if (ready?.let { newest == null || it.version == newest } == true) return install(app)
        if (known != null) {
            if (!known.hasApk) return openPage(app, known)
            start(app, known)
            if (!watched) tellBackground(app)
            return
        }
        if (!watched) toast(app, app.getString(R.string.checking_updates))
        run(app, State(Phase.CHECKING, message = "")) {
            when (val found = updates.checkForUpdates(BuildConfig.VERSION_NAME)) {
                is UpdateStatus.Available, is UpdateStatus.PatchAvailable -> if (found.hasApk) {
                    _state.value = starting(app, found, null)
                    if (!watched) tellBackground(app)
                    tried = found
                    download(app, found, null)
                } else {
                    openPage(app, found)
                    null
                }
                is UpdateStatus.Error -> throw CheckException(found.message)
                else -> {
                    toast(app, app.getString(R.string.already_latest_version, BuildConfig.VERSION_NAME))
                    null
                }
            }
        }
    }

    /** Tries again what failed: opening the installer, or downloading from the source that is fastest now. */
    fun retry(context: Context) =
        if (ready != null) install(context) else tried?.let { start(context, it) } ?: startLatest(context)

    /** Ends a running download, or puts away how one failed. */
    fun cancel(context: Context) {
        if (_state.value?.phase == Phase.READY) return
        job?.cancel()
        _state.value = ready?.let(::readyState)
        AppUpdateNotification.clear(context)
    }

    /** True when [version] is downloaded and only has to be installed. */
    fun has(version: String?): Boolean = version != null && ready?.version == version

    /** Opens the installer on what was downloaded; if that is gone or damaged, downloads it again. */
    fun install(context: Context) {
        if (_state.value?.running == true || opening?.isActive == true) return
        val app = context.applicationContext
        AppUpdateNotification.clear(app)
        opening = scope.launch {
            files.withLock {
                val found = load(app)
                val good = found != null && stillGood(app, found)
                // Meanwhile another download was asked for, or a check found another version.
                if (_state.value?.running == true || ready !== found) return@launch
                if (found != null && good) {
                    _state.value = readyState(found)
                    try {
                        PatchUpdateInstaller.installApk(app, found.apk)
                    } catch (e: Exception) {
                        failed(app, e)
                    }
                    return@launch
                }
                discard(app)
            }
            startLatest(app)
        }
    }

    /** Says that it goes on by itself, and where the user hears of it again. Not before there is something to download. */
    fun tellBackground(context: Context) {
        if (_state.value?.phase == Phase.CHECKING) return
        toast(context, context.getString(
            if (AppUpdateNotification.allowed(context)) R.string.update_in_background else R.string.update_in_background_quiet))
    }

    /** [target]: what it downloads, when that is known already. */
    private fun run(app: Context, first: State, target: UpdateStatus? = null, work: suspend () -> Ready?) {
        if (_state.value?.running == true) return
        AppUpdateOffer.answered(app)
        AppUpdateNotification.clear(app)
        tried = target
        ready = null
        _state.value = first
        job = scope.launch {
            files.withLock {
                var got: Ready? = null
                try {
                    withContext(Dispatchers.IO) { drop(app) }
                    got = work()
                    if (got == null) _state.value = null else finished(app, got)
                } catch (e: Exception) {
                    got = null
                    // Whoever cancelled it has set the state; by now it may be the next download's.
                    ensureActive()
                    AppLogger.e(TAG, "The update was not downloaded", e)
                    failed(app, e)
                } finally {
                    // The next download waits for this too.
                    if (got == null) withContext(NonCancellable + Dispatchers.IO) { drop(app) }
                }
            }
        }
        AppUpdateService.start(app)
    }

    private fun starting(app: Context, update: UpdateStatus, source: String?): State {
        val version = update.version.orEmpty()
        return when {
            source == null -> State(Phase.SELECTING_SOURCE, app.getString(R.string.patch_update_prepare_testing_mirrors, version), version)
            update is UpdateStatus.PatchAvailable ->
                State(Phase.DOWNLOADING_META, app.getString(R.string.patch_update_prepare_downloading, version), version)
            else -> State(Phase.DOWNLOADING, app.getString(R.string.full_update_preparing, version), version)
        }
    }

    /** A release without an APK can only be opened in the browser. */
    private fun openPage(app: Context, update: UpdateStatus) {
        val url = (update as? UpdateStatus.Available)?.updateUrl ?: return
        AppUpdateOffer.answered(app)
        runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { AppLogger.w(TAG, "Could not open the release page: ${it.message}") }
    }

    private suspend fun download(app: Context, update: UpdateStatus, source: String?): Ready? = when (update) {
        is UpdateStatus.PatchAvailable -> try {
            patch(app, update, source)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val full = update.fullApk() ?: throw e
            AppLogger.e(TAG, "The patch could not be used, taking the whole APK", e)
            // Unless a check found something newer to try by now.
            if (tried != null) tried = full
            _state.value = State(Phase.SELECTING_SOURCE, app.getString(R.string.patch_update_fallback_full), update.newVersion)
            withContext(Dispatchers.IO) { PatchUpdateInstaller.clear(app) }
            whole(app, full, null)
        }
        is UpdateStatus.Available -> whole(app, update, source)
        else -> null
    }

    private suspend fun patch(app: Context, update: UpdateStatus.PatchAvailable, mirror: String?): Ready {
        val own = currentCoroutineContext().job
        val onEvent: (PatchUpdateInstaller.ProgressEvent) -> Unit = { event ->
            _state.update { if (own.isActive) it?.after(app, event) else it }
        }
        val apk = if (mirror == null) {
            PatchUpdateInstaller.downloadAndPreparePatchUpdateWithProgress(app, update.patchUrl, update.metaUrl, onEvent)
        } else {
            PatchUpdateInstaller.downloadAndPreparePatchUpdateWithProgressUsingMirror(app, update.patchUrl, update.metaUrl, mirror, onEvent)
        }
        return checked(app, update.newVersion, apk)
    }

    private suspend fun whole(app: Context, update: UpdateStatus.Available, source: String?): Ready {
        val own = currentCoroutineContext().job
        val url = source ?: GithubReleaseUtil.fastestUrl(update.downloadUrl)
        _state.update { it?.stage(Phase.DOWNLOADING, app.getString(R.string.full_update_downloading)) }
        val apk = FullUpdateInstaller.download(app, url) { read, total, speed ->
            _state.update { if (own.isActive) it?.copy(readBytes = read, totalBytes = total, bytesPerSecond = speed) else it }
        }
        _state.update { it?.stage(Phase.VERIFYING, app.getString(R.string.update_checking_apk)) }
        return checked(app, update.newVersion, apk)
    }

    private fun State.stage(phase: Phase, message: String) = copy(
        phase = phase, message = message, readBytes = 0, totalBytes = null, bytesPerSecond = 0, chainScanned = 0, chainTotal = 0)

    internal fun State.after(app: Context, event: PatchUpdateInstaller.ProgressEvent): State = when (event) {
        is PatchUpdateInstaller.ProgressEvent.StageChanged -> stage(when (event.stage) {
            PatchUpdateInstaller.Stage.SELECTING_MIRROR -> Phase.SELECTING_SOURCE
            PatchUpdateInstaller.Stage.DOWNLOADING_META -> Phase.DOWNLOADING_META
            PatchUpdateInstaller.Stage.DOWNLOADING_PATCH -> Phase.DOWNLOADING
            PatchUpdateInstaller.Stage.APPLYING_PATCH -> Phase.APPLYING
            PatchUpdateInstaller.Stage.VERIFYING_APK -> Phase.VERIFYING
        }, event.message)
        is PatchUpdateInstaller.ProgressEvent.MirrorProbeStarted -> copy(
            message = app.getString(R.string.patch_update_testing_mirrors),
            mirrors = emptyMap(), mirrorsTried = 0, mirrorsTotal = event.total)
        is PatchUpdateInstaller.ProgressEvent.MirrorProbeResult ->
            copy(mirrors = mirrors + (event.name to event.summary), mirrorsTried = event.completed, mirrorsTotal = event.total)
        is PatchUpdateInstaller.ProgressEvent.MirrorSelected ->
            copy(message = app.getString(R.string.patch_update_selected_mirror, event.name))
        is PatchUpdateInstaller.ProgressEvent.ChainScanProgress -> copy(chainScanned = event.scanned, chainTotal = event.total)
        is PatchUpdateInstaller.ProgressEvent.DownloadProgress ->
            copy(readBytes = event.readBytes, totalBytes = event.totalBytes, bytesPerSecond = event.speedBytesPerSec)
    }

    private suspend fun finished(app: Context, got: Ready) {
        withContext(Dispatchers.IO) {
            prefs(app).edit().putString(READY_VERSION, got.version).putString(READY_APK, got.apk.path)
                .putString(READY_ON, BuildConfig.VERSION_NAME).commit()
        }
        ready = got
        _state.value = readyState(got)
        if (seen()) install(app) else AppUpdateNotification.ready(app, got.version)
    }

    private fun failed(app: Context, e: Exception) {
        val why = reason(app, e)
        _state.value = State(Phase.FAILED, why, _state.value?.version.orEmpty())
        if (!seen()) AppUpdateNotification.failed(app, why)
    }

    private fun readyState(ready: Ready) = State(Phase.READY, message = "", version = ready.version)

    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** What is downloaded, also before the app was last closed; null when another version is to be got by now. */
    private suspend fun load(app: Context): Ready? {
        ready?.let { return it }
        val kept = withContext(Dispatchers.IO) { kept(app) } ?: return null
        // Not over a download that began meanwhile.
        if (_state.value != null || UpdateManager.getInstance(app).updateStatus.value?.replaces(kept.version) == true) return null
        ready = kept
        _state.value = readyState(kept)
        return kept
    }

    private fun UpdateStatus.replaces(old: String): Boolean =
        this is UpdateStatus.UpToDate || version.let { it != null && it != old }

    /** What was downloaded over the version that is still installed, if the phone has not cleared it away. */
    private fun kept(app: Context): Ready? {
        val p = prefs(app)
        val version = p.getString(READY_VERSION, null) ?: return null
        val apk = p.getString(READY_APK, null)?.let(::File) ?: return null
        return if (p.getString(READY_ON, null) == BuildConfig.VERSION_NAME && apk.isFile) Ready(version, apk, checked = false) else null
    }

    private fun forget(app: Context) {
        ready = null
        _state.value = null
        AppUpdateNotification.clear(app)
    }

    private suspend fun discard(app: Context) {
        forget(app)
        withContext(Dispatchers.IO) { drop(app) }
    }

    private fun drop(app: Context) {
        prefs(app).edit().clear().commit()
        PatchUpdateInstaller.clear(app)
        FullUpdateInstaller.clear(app)
    }

    private suspend fun checked(app: Context, version: String, apk: File): Ready =
        if (withContext(Dispatchers.IO) { isUpdate(app, apk) }) Ready(version, apk, checked = true) else throw WrongApkException()

    /** Reads the whole file only the first time after the app was started. */
    private suspend fun stillGood(app: Context, found: Ready): Boolean {
        val before = found.checked
        found.checked = withContext(Dispatchers.IO) { if (before) found.apk.isFile else isUpdate(app, found.apk) }
        return found.checked
    }

    /** False for what could not be installed over this app: a damaged file, another app or signer, an older build. */
    private fun isUpdate(app: Context, apk: File): Boolean {
        val got = app.packageManager.getPackageArchiveInfo(apk.path, SIGNERS)
        val signers = got?.signers().orEmpty()
        return got != null && got.packageName == app.packageName &&
            PackageInfoCompat.getLongVersionCode(got) >= BuildConfig.VERSION_CODE &&
            signers.isNotEmpty() && signers == app.packageManager.getPackageInfo(app.packageName, SIGNERS).signers()
    }

    /** Both from Android 9 on: it reads a file's signers only when asked for the older kind, too. */
    @Suppress("DEPRECATION")
    private val SIGNERS = PackageManager.GET_SIGNATURES or
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers(): Set<Signature> =
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) signingInfo?.apkContentsSigners else signatures).orEmpty().toSet()

    /** Why an update could not be downloaded, and what to try. */
    private fun reason(app: Context, e: Exception): String = when (e) {
        is OrbitNet.BlockedException -> e.message
        is InterruptedIOException -> app.getString(if (OrbitNet.active) R.string.update_timeout_proxy else R.string.update_timeout)
        is IOException, is UpdateNet.SourceException -> app.getString(R.string.update_download_failed)
        is UpdateNet.StorageException -> app.getString(R.string.update_storage_failed)
        is WrongApkException -> app.getString(R.string.update_wrong_apk)
        else -> e.message
    } ?: app.getString(R.string.unknown_error)

    private fun toast(context: Context, text: String) =
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
}

/** The version found, or null when a check found none. */
internal val UpdateStatus.version: String?
    get() = when (this) {
        is UpdateStatus.Available -> newVersion
        is UpdateStatus.PatchAvailable -> newVersion
        else -> null
    }

/** The same version as a whole APK, if the release has one. */
internal fun UpdateStatus.PatchAvailable.fullApk(): UpdateStatus.Available? =
    fullApkUrl.takeIf { it.isNotBlank() }?.let { UpdateStatus.Available(newVersion, updateUrl, releaseNotes, it) }

/** False when the release can only be opened in the browser. */
internal val UpdateStatus.hasApk: Boolean
    get() = this is UpdateStatus.PatchAvailable || this is UpdateStatus.Available && downloadUrl.endsWith(".apk")

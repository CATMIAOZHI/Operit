package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.IntentCompat
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.ui.theme.OperitTheme
import com.ai.assistance.operit.util.AppLogger
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PICKER_TAG = "PageFilePicker"

/**
 * Android's file picker for a file field the user pressed on a page. It opens from a small screen
 * of its own, so it works over the browser window and its floating fallback alike, and its answer
 * survives that screen being rebuilt. The files chosen are copied into the app's cache before that
 * screen goes (reading them is allowed only while it lives), and the page gets the copies' paths.
 * Main thread, apart from the copying.
 */
internal object PageFilePickerCoordinator {
    private const val EXTRA_REQUEST_ID = "page_file_picker_request_id"
    private const val EXTRA_PICKER = "page_file_picker_intent"
    private const val UPLOADS_DIR = "page_file_uploads"
    private const val UPLOAD_KEEP_MS = 24 * 60 * 60 * 1000L
    /** The picker's screen did not show by then: the system kept it from opening. */
    private const val ATTACH_TIMEOUT_MS = 5_000L
    /** One pick copies at most this much: the cache is not for whole video libraries. */
    private const val MAX_COPY_BYTES = 1L shl 30

    private class TooLarge : IOException("The chosen files are too large")
    private class NotHandedOver : IOException("The picker answered with an address it may not hand over")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    /**
     * What each open picker's page waits for: the chosen files' paths, or null for none. It
     * answers whether the page took the files (it may have moved on).
     */
    private val pending = ConcurrentHashMap<String, (Array<String>?) -> Boolean>()
    /** How much each open picker may copy, and what the user reads when the files are larger. */
    private val limits = ConcurrentHashMap<String, Pair<Long, Int>>()
    /** The screen each open picker shows from, to close once the files are in. */
    private val screens = ConcurrentHashMap<String, WeakReference<PageFilePickerActivity>>()
    /** Pickers whose screen has shown. */
    private val attached = ConcurrentHashMap.newKeySet<String>()
    /** The copying under way for a picker that answered. */
    private val copying = ConcurrentHashMap<String, Job>()

    /**
     * Opens the picker [pickerIntent]; [onResult] gets the chosen files, at most [maxBytes] together.
     * Larger ones are refused with [tooLarge]. Null when it could not open.
     */
    fun open(
        context: Context,
        pickerIntent: Intent,
        maxBytes: Long = MAX_COPY_BYTES,
        tooLarge: Int = R.string.web_session_file_picker_too_large,
        onResult: (Array<String>?) -> Boolean,
    ): String? {
        val app = context.applicationContext
        val requestId = UUID.randomUUID().toString()
        limits[requestId] = maxBytes to tooLarge
        pending[requestId] = onResult
        val launched =
            runCatching {
                val intent =
                    Intent(app, PageFilePickerActivity::class.java)
                        .putExtra(EXTRA_REQUEST_ID, requestId)
                        .putExtra(EXTRA_PICKER, pickerIntent)
                val current = ActivityLifecycleManager.getCurrentActivity()
                if (current != null && !current.isFinishing && !current.isDestroyed) {
                    current.startActivity(intent)
                } else {
                    app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { AppLogger.w(PICKER_TAG, "Could not open the file picker: ${it.javaClass.simpleName}") }.isSuccess
        if (!launched) {
            pending.remove(requestId)
            limits.remove(requestId)
            return null
        }
        // The system may drop the start without a word (an app in the background): no screen
        // shows, the page hears "none" and the user why.
        main.postDelayed(
            {
                if (requestId !in attached && pending.containsKey(requestId)) {
                    AppLogger.w(PICKER_TAG, "The file picker's screen never showed")
                    Toast.makeText(app, R.string.web_session_file_picker_unavailable, Toast.LENGTH_SHORT).show()
                    deliver(requestId, null)
                }
            },
            ATTACH_TIMEOUT_MS,
        )
        scope.launch { dropOldUploads(app) }
        return requestId
    }

    /** The page no longer waits (closed): the picker's answer goes nowhere. */
    fun forget(requestId: String) {
        pending.remove(requestId) ?: return
        end(requestId)
    }

    /** The picker's screen showed; false when its page no longer waits (it closes then). */
    internal fun attach(requestId: String, screen: PageFilePickerActivity): Boolean {
        if (!pending.containsKey(requestId)) return false
        screens[requestId] = WeakReference(screen)
        // The floating browser covers everything: it steps aside while the picker shows.
        if (attached.add(requestId)) StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(true)
        return true
    }

    internal fun isCopying(requestId: String): Boolean = copying.containsKey(requestId)

    /** The picker closed without files, could not show, or the user stopped the copying. */
    internal fun cancel(requestId: String) = deliver(requestId, null)

    /** The picker's files: checked, copied, then handed to the page; the picker's screen closes after. */
    internal fun chosen(requestId: String, uris: List<Uri>, context: Context) {
        val app = context.applicationContext
        if (!pending.containsKey(requestId)) {
            end(requestId)
            return
        }
        val folder = File(File(app.cacheDir, UPLOADS_DIR), requestId)
        val (maxBytes, tooLarge) = limits[requestId] ?: return
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var failure: Throwable? = null
                // Set on the main thread once the copies went to the page; any other ending
                // (failure, back, closed tab, a newer picker) removes them here, off the main thread.
                var handedOver = false
                try {
                    val copies =
                        try {
                            // Only what the picker handed over for reading: not a file:// path,
                            // not the app's own files.
                            val own = ownAuthorities(app)
                            if (!uris.all { isHandedOver(app, it, own) }) throw NotHandedOver()
                            copyChosen(folder, uris, app.contentResolver, maxBytes)
                        } catch (stopped: CancellationException) {
                            throw stopped
                        } catch (error: Exception) {
                            failure = error
                            AppLogger.w(PICKER_TAG, "Could not read the chosen files: ${error.javaClass.simpleName}")
                            null
                        }
                    withContext(Dispatchers.Main) {
                        // Stopped meanwhile: nothing goes to the page.
                        if (copying.remove(requestId) == null) return@withContext
                        if (copies == null) {
                            val message =
                                if (failure is TooLarge) tooLarge
                                else R.string.web_session_file_picker_read_failed
                            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                        }
                        val files = copies?.takeIf { it.isNotEmpty() }?.toTypedArray()
                        // Kept only when the page took them.
                        handedOver = deliver(requestId, files) && files != null
                    }
                } finally {
                    if (!handedOver) folder.deleteRecursively()
                }
            }
        copying[requestId] = job
        screens[requestId]?.get()?.showCopying()
        job.start()
    }

    /** True when the page took [files]. */
    private fun deliver(requestId: String, files: Array<String>?): Boolean {
        val waiting = pending.remove(requestId)
        end(requestId)
        return waiting?.invoke(files) ?: false
    }

    /** Whatever is left of a picker: its copying stops, its screen closes, the browser comes back. */
    private fun end(requestId: String) {
        copying.remove(requestId)?.cancel()
        attached.remove(requestId)
        limits.remove(requestId)
        screens.remove(requestId)?.get()?.finishQuietly()
        if (pending.isEmpty()) StandardBrowserSessionTools.browserHost?.stepAsideForSystemScreen(false)
    }

    /**
     * A content address the picker granted this app to read, from another app. A file:// path
     * or an address of the app's own files would hand the page what only the app may read.
     */
    private fun isHandedOver(context: Context, uri: Uri, ownAuthorities: Set<String>): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        // "10@authority" names the same provider for another user.
        val authority = uri.authority?.substringAfter('@') ?: return false
        if (authority in ownAuthorities) return false
        return context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ownAuthorities(context: Context): Set<String> =
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers
                ?.flatMap { it.authority.orEmpty().split(';') }
                ?.filter { it.isNotBlank() }
                ?.toSet()
        }.getOrNull().orEmpty()

    private suspend fun copyChosen(folder: File, uris: List<Uri>, resolver: ContentResolver, maxBytes: Long): List<String> = coroutineScope {
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        // A provider stuck answering lets go when the copying stops: its question is called off
        // and the file it is reading is closed, from a watcher on another thread.
        val signal = CancellationSignal()
        val reading = java.util.concurrent.atomic.AtomicReference<java.io.Closeable?>()
        val watcher =
            // Started at once: a stop that comes before the copying gets going still reaches it.
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    try {
                        signal.cancel()
                    } finally {
                        runCatching { reading.getAndSet(null)?.close() }
                    }
                }
            }
        try {
            uris.mapIndexed { index, uri ->
                coroutineContext.ensureActive()
                // A folder per file: two chosen files may have the same name.
                val target = File(File(folder, index.toString()), safeName(displayName(resolver, uri, signal)))
                target.parentFile?.mkdirs()
                val input =
                    resolver.openAssetFileDescriptor(uri, "r", signal)?.createInputStream()
                        ?: throw IOException("The file could not be opened")
                reading.set(input)
                input.use { source ->
                    // Stopped while it opened: the watcher may have looked before the file was
                    // known, so the copying looks again before the first read.
                    coroutineContext.ensureActive()
                    target.outputStream().use { sink ->
                        while (true) {
                            val read = source.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > maxBytes) throw TooLarge()
                            sink.write(buffer, 0, read)
                            coroutineContext.ensureActive()
                        }
                    }
                }
                reading.set(null)
                // The engine takes plain paths (or content:// addresses), not file:// ones.
                target.absolutePath
            }
        } finally {
            reading.set(null)
            watcher.cancel()
        }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri, signal: CancellationSignal): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment

    private fun safeName(name: String?): String =
        name.orEmpty().substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|\\u0000-\\u001f]"), "_").trim()
            .take(120).ifBlank { "file" }.let { if (it == "." || it == "..") "file" else it }

    /** Copies a day old are gone: the page read them long ago. Pickers still open keep theirs. */
    private fun dropOldUploads(context: Context) {
        val now = System.currentTimeMillis()
        File(context.cacheDir, UPLOADS_DIR).listFiles()?.forEach { folder ->
            if (pending.containsKey(folder.name) || copying.containsKey(folder.name)) return@forEach
            // The newest write: when its copying finished.
            val finished = folder.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
            if (now - finished > UPLOAD_KEEP_MS) folder.deleteRecursively()
        }
    }

    internal fun requestIdExtra(): String = EXTRA_REQUEST_ID

    internal fun pickerExtra(): String = EXTRA_PICKER
}

/**
 * An invisible screen that opens the picker and stays until the chosen files are copied; a long
 * copy shows a small "reading" note there, which back or Cancel stops.
 */
class PageFilePickerActivity : ComponentActivity() {
    private var requestId = ""
    /** The answer went to the coordinator, or it closed this screen itself. */
    private var done = false
    private var copying by mutableStateOf(false)

    // Registered with the screen: rebuilt while the picker shows, it still gets the answer.
    private val picker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = if (result.resultCode == Activity.RESULT_OK) chosenUris(result.data) else emptyList()
            if (uris.isEmpty()) {
                done = true
                PageFilePickerCoordinator.cancel(requestId)
            } else {
                PageFilePickerCoordinator.chosen(requestId, uris, this)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        requestId = intent.getStringExtra(PageFilePickerCoordinator.requestIdExtra()).orEmpty()
        val target = IntentCompat.getParcelableExtra(intent, PageFilePickerCoordinator.pickerExtra(), Intent::class.java)
        if (requestId.isBlank() || target == null) {
            failToOpen()
            return
        }
        // The page stopped waiting (or the app restarted meanwhile): nothing to do here.
        if (!PageFilePickerCoordinator.attach(requestId, this)) {
            finishQuietly()
            return
        }
        copying = PageFilePickerCoordinator.isCopying(requestId)
        // Back while the files are read stops it at once: nothing may reach the page after.
        onBackPressedDispatcher.addCallback(this) { stop() }
        setContent {
            OperitTheme(updateSystemBars = false) {
                if (copying) CopyingNote(onStop = ::stop)
            }
        }
        if (savedInstanceState == null) {
            try {
                picker.launch(target)
            } catch (error: RuntimeException) {
                AppLogger.w(PICKER_TAG, "The file picker did not open: ${error.javaClass.simpleName}")
                failToOpen()
            }
        }
    }

    override fun onDestroy() {
        // Closed by the user (back, Cancel) before the files went in: the page gets none.
        if (isFinishing && !isChangingConfigurations && !done) PageFilePickerCoordinator.cancel(requestId)
        super.onDestroy()
    }

    internal fun showCopying() {
        copying = true
    }

    /** The user called it off: the page gets nothing, this screen closes. */
    private fun stop() {
        done = true
        PageFilePickerCoordinator.cancel(requestId)
        finishQuietly()
    }

    internal fun finishQuietly() {
        done = true
        if (!isFinishing) {
            finish()
            overridePendingTransition(0, 0)
        }
    }

    private fun failToOpen() {
        Toast.makeText(this, R.string.web_session_file_picker_unavailable, Toast.LENGTH_SHORT).show()
        done = true
        if (requestId.isNotBlank()) PageFilePickerCoordinator.cancel(requestId)
        finishQuietly()
    }

    private fun chosenUris(data: Intent?): List<Uri> {
        if (data == null) return emptyList()
        val clip = data.clipData
        val fromClip = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        return fromClip.ifEmpty { listOfNotNull(data.data) }
    }
}

/** Shows only when reading takes a moment, so a quick pick never flashes it. */
@Composable
private fun CopyingNote(onStop: () -> Unit) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(400)
        visible = true
    }
    if (!visible) return
    AlertDialog(
        onDismissRequest = onStop,
        properties = DialogProperties(dismissOnClickOutside = false),
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                Text(stringResource(R.string.web_session_file_picker_copying))
            }
        },
        confirmButton = { TextButton(onClick = onStop) { Text(stringResource(android.R.string.cancel)) } },
    )
}

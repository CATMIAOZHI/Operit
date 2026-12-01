package com.ai.assistance.operit.util

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.provider.MediaStore
import com.ai.assistance.operit.BuildConfig
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One heap dump, taken when the heap is nearly full and Orbit's developer mode is on, so a crash
 * from running out of memory can be traced to what filled it. Only the latest is kept, for a week;
 * it holds everything the app had in memory (chats, keys), so it never leaves the phone unless the
 * user exports it.
 *
 * Each dump is written under a temporary name and published by renaming it to a name of its own
 * (its time and heap figures), so a reader never sees a half-written one and an export always reads
 * the very dump it was offered. Only the main process writes or removes them; the crash page only reads.
 */
object HeapSnapshot {
    private const val DIR = "heap-snapshots"
    private const val PREFIX = "heap-"
    private const val SUFFIX = ".hprof"
    private const val TEMP_SUFFIX = ".tmp"
    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    /** Room left on the disk beyond the dump itself. */
    private const val SPARE_BYTES = 512L * 1024 * 1024
    private const val EXPORT_PREFIX = "orbit_heap_"
    private const val PART_SUFFIX = ".part"
    /** A temporary export untouched this long was cut off, not still being written. */
    private const val STALE_PART_MS = 60L * 60 * 1000

    /** A kept snapshot: when it was taken, and how full the heap was then. */
    data class Info(val file: File, val takenAt: Long, val heapUsedBytes: Long, val heapMaxBytes: Long)

    /** An exported zip: its address to share, its name, and its folder when not Downloads/operit. */
    data class Exported(val uri: Uri, val fileName: String, val folder: String?)

    /** Result of capturing a heap dump. */
    sealed class CaptureResult {
        data class Saved(val info: Info, val elapsedMs: Long) : CaptureResult()
        data object NoSpace : CaptureResult()
        data class Failed(val reason: String) : CaptureResult()
    }

    @Volatile private var dumpedThisRun = false

    private fun dir(context: Context) = File(context.noBackupFilesDir, DIR)

    private fun parse(file: File): Info? {
        if (!file.name.startsWith(PREFIX) || !file.name.endsWith(SUFFIX)) return null
        val parts = file.name.removePrefix(PREFIX).removeSuffix(SUFFIX).split('-')
        val takenAt = parts.getOrNull(0)?.toLongOrNull() ?: return null
        return Info(file, takenAt, parts.getOrNull(1)?.toLongOrNull() ?: 0L, parts.getOrNull(2)?.toLongOrNull() ?: 0L)
    }

    private fun published(context: Context): List<Info> =
        dir(context).listFiles()?.mapNotNull(::parse)?.sortedByDescending { it.takenAt }.orEmpty()

    /**
     * Main process, at start: removes what a dump cut off midway left behind, and snapshots past
     * their week. No dump of this process runs yet, so no temporary file is anyone's.
     * Synchronized with capture so periodic hourly cleanups never delete an active dump's temp file.
     */
    @Synchronized
    fun cleanUp(context: Context) {
        dir(context).listFiles()?.forEach { file ->
            val info = parse(file)
            if (info == null || System.currentTimeMillis() - info.takenAt > KEEP_MS) file.delete()
        }
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let(::removeStaleParts)
    }

    /** Zips an export cut off midway (its process killed) left in [folder]; one being written now is younger. */
    private fun removeStaleParts(folder: File) {
        val now = System.currentTimeMillis()
        folder.listFiles { f -> f.name.startsWith(EXPORT_PREFIX) && f.name.endsWith(PART_SUFFIX) }
            ?.filter { now - it.lastModified() > STALE_PART_MS }
            ?.forEach { it.delete() }
    }

    /**
     * Main process: dumps the heap, at most once per run. The whole app stands still while the dump
     * is written (seconds, more on a slow disk). Returns what was noted for the diagnostics log.
     */
    @Synchronized
    fun captureOnce(context: Context, heapUsedBytes: Long, heapMaxBytes: Long): String? {
        if (dumpedThisRun) return null
        val result = captureInternal(context, heapUsedBytes, heapMaxBytes, markDumped = true)
        return when (result) {
            is CaptureResult.Saved -> "heap_snapshot=saved ms=${result.elapsedMs}"
            CaptureResult.NoSpace -> "heap_snapshot=skipped_no_space"
            is CaptureResult.Failed -> "heap_snapshot=failed:${result.reason}"
        }
    }

    /**
     * Main process (developer mode): captures a heap dump on demand without consuming the
     * automatic [captureOnce] budget. Pauses the process for a few seconds while dumping.
     */
    @Synchronized
    fun captureNow(context: Context): CaptureResult {
        val runtime = Runtime.getRuntime()
        val max = runtime.maxMemory()
        val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        return captureInternal(context, used, max, markDumped = false)
    }

    private fun captureInternal(
        context: Context,
        heapUsedBytes: Long,
        heapMaxBytes: Long,
        markDumped: Boolean,
    ): CaptureResult {
        val dir = dir(context).apply { mkdirs() }
        val existing = published(context)
        val needed = heapUsedBytes * 2 + SPARE_BYTES
        // Never delete the previous snapshot before a new one is published: if space is low or the
        // dump fails, the older valid snapshot stays intact.
        if (dir.usableSpace < needed) return CaptureResult.NoSpace
        if (markDumped) dumpedThisRun = true
        val takenAt = maxOf(System.currentTimeMillis(), (existing.firstOrNull()?.takenAt ?: 0L) + 1L)
        val name = "$PREFIX$takenAt-$heapUsedBytes-$heapMaxBytes$SUFFIX"
        val temp = File(dir, name + TEMP_SUFFIX)
        val target = File(dir, name)
        val started = android.os.SystemClock.elapsedRealtime()
        return try {
            Debug.dumpHprofData(temp.absolutePath)
            if (!temp.renameTo(target)) error("rename")
            existing.forEach { if (it.file != target) it.file.delete() }
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            CaptureResult.Saved(Info(target, takenAt, heapUsedBytes, heapMaxBytes), elapsed)
        } catch (e: Exception) {
            CaptureResult.Failed(e.javaClass.simpleName)
        } finally {
            // Whatever was not published is removed, even after an OutOfMemoryError.
            temp.delete()
        }
    }

    /** The newest kept snapshot within its week, or null. Only reads. */
    fun latest(context: Context): Info? =
        published(context).firstOrNull { System.currentTimeMillis() - it.takenAt <= KEEP_MS }

    /** Formats [takenAt] as time-only when on the same local calendar day, else date and time. */
    fun formatTakenAt(takenAt: Long, now: Long = System.currentTimeMillis()): String {
        val takenCal = Calendar.getInstance().apply { timeInMillis = takenAt }
        val nowCal = Calendar.getInstance().apply { timeInMillis = now }
        val sameDay =
            takenCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
                takenCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        val format =
            if (sameDay) DateFormat.getTimeInstance(DateFormat.SHORT)
            else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        return format.format(Date(takenAt))
    }

    /**
     * Saves [info]'s snapshot zipped into Downloads/operit (on Android 8 and 9 the app's own
     * download folder, which needs no storage permission) and says where it went.
     * The dump is opened first, so one replaced meanwhile fails here instead of another going out.
     * [checkActive] is called between blocks and throws to stop; nothing half-written is left.
     */
    fun export(context: Context, info: Info, checkActive: () -> Unit): Exported {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(info.takenAt))
        val name = "orbit_heap_$stamp.zip"
        return info.file.inputStream().use { source ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) exportToMediaStore(context, name, stamp, info, source, checkActive)
            else exportToFile(context, name, stamp, info, source, checkActive)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun exportToMediaStore(
        context: Context, name: String, stamp: String, info: Info, source: InputStream, checkActive: () -> Unit,
    ): Exported {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/operit")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Could not create $name")
        var published = false
        try {
            val out = resolver.openOutputStream(uri) ?: error("Could not open $name")
            writeZip(out, stamp, info, source, checkActive)
            // Stopped after the last block (while the zip was closed) still leaves nothing behind.
            checkActive()
            published = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) > 0
            if (!published) error("Could not publish $name")
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }
        // A name already taken in Downloads gets another one from the system; the page shows that.
        val shownName = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: name
        return Exported(uri, shownName, null)
    }

    /**
     * Android 8 and 9: the app's own download folder, shared through its file provider. Written
     * to a temporary file and given a free name only when whole, so an earlier export stays as it was.
     */
    private fun exportToFile(
        context: Context, name: String, stamp: String, info: Info, source: InputStream, checkActive: () -> Unit,
    ): Exported {
        val folder = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: error("No storage to save to")
        if (!folder.isDirectory && !folder.mkdirs()) error("Could not create ${folder.path}")
        removeStaleParts(folder)
        val temp = File.createTempFile(EXPORT_PREFIX, PART_SUFFIX, folder)
        try {
            writeZip(temp.outputStream(), stamp, info, source, checkActive)
            checkActive()
            val base = name.removeSuffix(".zip")
            // Include PID so concurrent exports from the main and :crash processes cannot pick the
            // same destination and overwrite each other on POSIX rename; synchronize within this PID.
            val pidBase = "${base}_p${android.os.Process.myPid()}"
            val file = synchronized(exportFileLock) {
                val target = generateSequence(1) { it + 1 }
                    .map { n -> File(folder, if (n == 1) "$pidBase.zip" else "${pidBase}_$n.zip") }
                    .first { !it.exists() }
                if (!temp.renameTo(target)) error("Could not save ${target.name}")
                target
            }
            return Exported(
                androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file),
                file.name,
                folder.absolutePath,
            )
        } finally {
            temp.delete()
        }
    }

    private val exportFileLock = Any()

    /** The dump and a note of its figures; the fastest level keeps a few hundred MB from taking minutes. */
    private fun writeZip(out: OutputStream, stamp: String, info: Info, source: InputStream, checkActive: () -> Unit) {
        ZipOutputStream(out.buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            zip.putNextEntry(ZipEntry("heap_$stamp$SUFFIX"))
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val read = source.read(buffer)
                if (read < 0) break
                zip.write(buffer, 0, read)
            }
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("heap-snapshot.txt"))
            zip.write(
                ("taken_at=${info.takenAt}\nheap_used_bytes=${info.heapUsedBytes}\n" +
                    "heap_max_bytes=${info.heapMaxBytes}\nexported_by=${BuildConfig.VERSION_NAME}\n").toByteArray(Charsets.UTF_8)
            )
            zip.closeEntry()
        }
    }
}

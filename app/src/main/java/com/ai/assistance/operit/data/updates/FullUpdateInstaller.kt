package com.ai.assistance.operit.data.updates

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object FullUpdateInstaller {
    private const val WORK_DIR_NAME = "full_update"

    /** Downloads the whole APK at [apkUrl]; see [UpdateNet.download] for [onProgress]. */
    suspend fun download(
        context: Context,
        apkUrl: String,
        onProgress: (readBytes: Long, totalBytes: Long?, bytesPerSecond: Long?) -> Unit
    ): File = withContext(Dispatchers.IO) {
        clear(context)
        // One folder per attempt: a cancelled attempt that is still unwinding deletes only its own.
        val workDir = File(File(context.cacheDir, WORK_DIR_NAME), "attempt_${System.nanoTime()}").apply { mkdirs() }
        val apkFile = File(workDir, "update.apk")
        try {
            UpdateNet.download(apkUrl, apkFile, onProgress)
        } catch (e: Throwable) {
            runCatching { workDir.deleteRecursively() }
            throw e
        }
        apkFile
    }

    /** Deletes what was downloaded. */
    fun clear(context: Context) {
        runCatching { File(context.cacheDir, WORK_DIR_NAME).deleteRecursively() }
    }
}

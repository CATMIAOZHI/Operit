package com.ai.assistance.operit.data.updates

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object FullUpdateInstaller {
    enum class Stage {
        DOWNLOADING_APK,
        READY_TO_INSTALL
    }

    sealed class ProgressEvent {
        data class StageChanged(val stage: Stage, val message: String) : ProgressEvent()
        data class DownloadProgress(
            val readBytes: Long,
            val totalBytes: Long?,
            /** Null while nothing comes. */
            val speedBytesPerSec: Long?
        ) : ProgressEvent()
    }

    private const val WORK_DIR_NAME = "full_update"

    suspend fun downloadAndPrepareUpdate(
        context: Context,
        apkUrl: String,
        downloadMessage: String,
        readyMessage: String,
        onEvent: (ProgressEvent) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val workDir = prepareCleanWorkDir(context)
        val apkFile = File(workDir, "update.apk")

        onEvent(ProgressEvent.StageChanged(Stage.DOWNLOADING_APK, downloadMessage))
        try {
            UpdateNet.download(apkUrl, apkFile) { read, total, speed ->
                onEvent(ProgressEvent.DownloadProgress(read, total, speed))
            }
        } catch (e: Throwable) {
            runCatching { workDir.deleteRecursively() }
            throw e
        }

        onEvent(ProgressEvent.StageChanged(Stage.READY_TO_INSTALL, readyMessage))
        apkFile
    }

    private fun prepareCleanWorkDir(context: Context): File {
        // One folder per attempt: a cancelled attempt that is still unwinding deletes only its own.
        val baseDir = File(context.cacheDir, WORK_DIR_NAME)
        runCatching { baseDir.deleteRecursively() }
        return File(baseDir, "attempt_${System.nanoTime()}").apply { mkdirs() }
    }
}

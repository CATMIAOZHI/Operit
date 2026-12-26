package com.ai.assistance.operit.core.application

import android.content.Context
import androidx.work.WorkManager
import com.ai.assistance.operit.util.AppLogger
import java.io.File

/**
 * What removed features left behind on an upgraded install: the old workflows' timers, still queued
 * in WorkManager, and the web packager's downloaded templates. Workflow files stay where they are.
 */
internal object RetiredFeatures {
    private const val TAG = "RetiredFeatures"

    /** WorkManager tags every request with its worker's class name, so this reaches only workflows. */
    private const val WORKER_TAG = "com.ai.assistance.operit.core.workflow.WorkflowWorker"
    private const val DONE_FILE = "workflow_schedules_cancelled"

    /** Blocking; each part does its work once. */
    fun cleanUp(context: Context) {
        cancelWorkflowTimers(context)
        // Up to 60 MB that no page lists any more.
        File(context.filesDir, "downloaded_resources/templates-v1").deleteRecursively()
    }

    /** A failed attempt leaves no mark, so the next start tries again. */
    private fun cancelWorkflowTimers(context: Context) {
        val done = File(context.noBackupFilesDir, DONE_FILE)
        if (done.exists()) return
        runCatching {
            WorkManager.getInstance(context).cancelAllWorkByTag(WORKER_TAG).result.get()
            done.createNewFile()
        }.onFailure { AppLogger.w(TAG, "Failed to cancel the old workflow timers", it) }
    }
}

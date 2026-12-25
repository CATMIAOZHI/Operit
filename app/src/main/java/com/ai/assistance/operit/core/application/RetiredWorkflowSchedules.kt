package com.ai.assistance.operit.core.application

import android.content.Context
import androidx.work.WorkManager
import com.ai.assistance.operit.util.AppLogger
import java.io.File

/**
 * The old workflows are gone, but an upgraded install still has their timers queued in WorkManager.
 * Cancels those once. Workflow files stay where they are.
 */
internal object RetiredWorkflowSchedules {
    private const val TAG = "RetiredWorkflowSchedules"

    /** WorkManager tags every request with its worker's class name, so this reaches only workflows. */
    private const val WORKER_TAG = "com.ai.assistance.operit.core.workflow.WorkflowWorker"
    private const val DONE_FILE = "workflow_schedules_cancelled"

    /** Blocking. A failed attempt leaves no mark, so the next start tries again. */
    fun cancelOnce(context: Context) {
        val done = File(context.noBackupFilesDir, DONE_FILE)
        if (done.exists()) return
        runCatching {
            WorkManager.getInstance(context).cancelAllWorkByTag(WORKER_TAG).result.get()
            done.createNewFile()
        }.onFailure { AppLogger.w(TAG, "Failed to cancel the old workflow timers", it) }
    }
}

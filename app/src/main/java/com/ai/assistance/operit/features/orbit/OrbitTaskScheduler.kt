package com.ai.assistance.operit.features.orbit

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Decides when Orbit's tasks are next due and sets one WorkManager wake-up for then. The wake-up
 * only hands over to [OrbitTaskHost], which runs the tasks in Operit's keep-alive service.
 */
object OrbitTaskScheduler {
    /** Runner workers of older versions; cancelled so a queued one never runs a task. */
    private const val WORK = "orbit_durable_tasks"
    private const val LONG_WORK = "orbit_durable_long_tasks"
    private const val WAKE = "orbit_durable_task_wakeup"
    /** While lanes run; separate from [WAKE] so the two never replace each other. */
    private const val SAFETY = "orbit_durable_task_safety"
    /** A retry after a failure; separate from [WAKE], so it never puts off a task due sooner. */
    private const val RETRY = "orbit_durable_task_retry"
    /** When the pending [RETRY] goes off (0: none known); a later retry never replaces a sooner one. */
    private var retryAt = 0L
    private const val BUSY_LANE_SAFETY_WAKE_MS = 30 * 60_000L
    private const val ALARM_REQUEST = 0x0B17
    /** A wake-up this close is left to WorkManager alone; the exact alarm is for the ones a sleeping phone would put off. */
    private const val ALARM_MIN_DELAY_MS = 60_000L
    /**
     * One reschedule at a time: each reads the tasks and then sets or cancels the single wake-up, so
     * an older read finishing last could cancel or postpone a wake-up a newer task needs.
     */
    private val lock = Mutex()

    /**
     * [fromWorker]: called when a lane ends, so a due task waits a little before the next wake-up.
     * [syncPlaces]: false when the caller syncs the watched places itself.
     */
    suspend fun reschedule(context: Context, fromWorker: Boolean = false, restore: Boolean = false,
        syncPlaces: Boolean = true) {
        lock.withLock { rescheduleLocked(context, fromWorker, restore) }
        // Outside the lock: it may wait half a minute for a location fix, and reads what it needs itself.
        if (syncPlaces) OrbitGeofence.sync(context)
    }

    private suspend fun rescheduleLocked(context: Context, fromWorker: Boolean, restore: Boolean) {
        val settings = OrbitPreferences.getInstance(context).current()
        val active = settings.active?.takeUnless { it.deleting }
        OrbitTaskRunner.cancelUnlessActive(active?.id)
        val manager = WorkManager.getInstance(context)
        if (active == null) {
            manager.cancelUniqueWork(WAKE)
            cancelExtraWakes(context, manager)
            return
        }
        val repo = OrbitTaskRepository(context)
        val zoneChanged = repo.refreshCalendarTimeZone(active.id)
        val tasks = repo.dao.activeTasks(active.id)
        val now = System.currentTimeMillis()
        var due: Long? = null
        for (task in tasks) {
            if (task.goalId.isNotEmpty() && repo.dao.goalState(task.goalId) != "ACTIVE") continue
            if (OrbitTaskRepository.prechecked(task) && repo.dao.hasPendingResult(task.id)) continue
            val event = repo.dao.pendingEvent(task.id, task.version)
            if (event == null && (task.scheduleMode == "EVENT" || task.kind == OrbitGeofence.KIND)) continue
            val run = event?.let { repo.dao.eventRun(it.id) }
            val retryAt = when {
                event == null -> task.nextRunAt
                // An event put back (busy chat, quiet time) carries its new time.
                run == null -> maxOf(now, event.dueAt)
                run.bootId != OrbitTaskRunner.bootId(context) -> now
                else -> minOf(run.leaseUntilWall, now + 120_000)
            }
            // A run in progress here, or a due task waiting for its busy lane, is rescheduled by
            // that lane when it ends; waking every few seconds for hours would only burn
            // battery. A slow safety wake-up still covers a process that dies mid-run.
            if ((run != null && (OrbitTaskRunner.isRunningHere(run.id) || OrbitWake.isWatching(run.handoffTurnId))) ||
                (run == null && retryAt <= now && OrbitTaskHost.laneBusy(task))) {
                val safety = now + BUSY_LANE_SAFETY_WAKE_MS
                due = minOf(due ?: safety, safety)
                continue
            }
            due = minOf(due ?: retryAt, retryAt)
        }
        // A waiting task's request an older build let Orbit leave out asks again; it is then posted
        // as a message, so this happens once.
        repo.dao.reopenUntoldWaitingRequestsIfAny(active.id)
        for (delivery in repo.dao.pendingDeliveries(active.id)) {
            val ready = OrbitDelivery.dueAt(context, delivery, now).coerceAtLeast(now + 60_000)
            due = minOf(due ?: ready, ready)
        }
        // A killed process leaves HANDING rows; live slow replies retain a modest safety wake-up.
        for (delivery in repo.dao.handingDeliveries(active.id)) {
            val ready = if (OrbitWake.isWatching(delivery.handoffTurnId)) now + BUSY_LANE_SAFETY_WAKE_MS else now + 60_000
            due = minOf(due ?: ready, ready)
        }
        if (due == null) {
            manager.cancelUniqueWork(WAKE)
            cancelExtraWakes(context, manager)
            return
        }
        val delay = (due - now).coerceAtLeast(if (fromWorker) 15_000 else 0)
        val request = OneTimeWorkRequestBuilder<OrbitTaskWakeWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build()
        manager.enqueueUniqueWork(WAKE,
            if (restore && !zoneChanged) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE, request)
        setExactAlarm(context, if (delay >= ALARM_MIN_DELAY_MS) now + delay else null)
    }

    /** Nothing is waiting: an old retry or alarm would only start the service for nothing. */
    private fun cancelExtraWakes(context: Context, manager: WorkManager) {
        synchronized(this) {
            manager.cancelUniqueWork(RETRY)
            retryAt = 0L
        }
        setExactAlarm(context, null)
    }

    private fun alarmIntent(context: Context, create: Boolean): PendingIntent? = PendingIntent.getBroadcast(
        context, ALARM_REQUEST, Intent(context, OrbitTaskAlarmReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE)

    /**
     * WorkManager's wake-up may come much later while the phone sleeps. When the user allows exact
     * alarms, one also goes off at [at] (null: none); both only call [wake], which is safe to repeat.
     * Without that permission the WorkManager wake-up stands alone, as before.
     */
    private fun setExactAlarm(context: Context, at: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        if (at == null || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarms.canScheduleExactAlarms())) {
            alarmIntent(context, create = false)?.let(alarms::cancel)
            return
        }
        val intent = alarmIntent(context, create = true) ?: return
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        } catch (e: SecurityException) {
            // The permission was taken back just now; the WorkManager wake-up still stands.
            com.ai.assistance.operit.util.AppLogger.w("OrbitTasks", "Exact alarm not set: ${e.message}")
        }
    }

    fun wake(context: Context) {
        // Scheduling changes replace the small wake-up, never a running model turn.
        OrbitTaskHost.wake(context)
    }

    /** A wake-up after [delayMs], for a lane that could not run now (service refused, a failure). */
    fun wakeAfter(context: Context, delayMs: Long) {
        val at = System.currentTimeMillis() + delayMs
        // Checked and enqueued together, so a later retry can never be the last one written.
        synchronized(this) {
            if (retryAt > System.currentTimeMillis() && retryAt <= at) return
            WorkManager.getInstance(context).enqueueUniqueWork(RETRY, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<OrbitTaskWakeWorker>().setInitialDelay(delayMs, TimeUnit.MILLISECONDS).build())
            retryAt = at
        }
    }

    /**
     * A wake-up in 30 minutes, set while tasks run: the process may die before a lane ends and
     * schedules the next one. Each wake-up that finds the lanes still running sets it again.
     */
    fun armSafetyWake(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(SAFETY, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<OrbitTaskWakeWorker>()
                .setInitialDelay(BUSY_LANE_SAFETY_WAKE_MS, TimeUnit.MILLISECONDS).build())
    }

    fun cancelSafetyWake(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(SAFETY)
    }

    suspend fun migrateAndSchedule(context: Context, restore: Boolean = false) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork("orbit_daily_check_in")
        manager.cancelUniqueWork("orbit_manual_check_in")
        manager.cancelUniqueWork(WORK)
        manager.cancelUniqueWork(LONG_WORK)
        OrbitTaskRepository(context).retireDaily()
        reschedule(context, restore = restore)
    }
}

/** A system time-zone change also reschedules tasks when the app has no open screen. */
class OrbitTimeZoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        // Messages sent from now on carry the new zone when they reach the model.
        OrbitMessageTime.recordZoneChange(context, intent.getStringExtra(Intent.EXTRA_TIMEZONE), System.currentTimeMillis())
        WorkManager.getInstance(context).enqueueUniqueWork("orbit_calendar_timezone", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<OrbitTimeZoneWorker>().build())
    }
}

class OrbitTimeZoneWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        OrbitTaskScheduler.reschedule(applicationContext)
        return Result.success()
    }
}

class OrbitTaskWakeWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        OrbitTaskScheduler.wake(applicationContext)
        return Result.success()
    }
}

/** The exact alarm set beside the WorkManager wake-up (see OrbitTaskScheduler.reschedule). */
class OrbitTaskAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        OrbitTaskScheduler.wake(context)
    }
}

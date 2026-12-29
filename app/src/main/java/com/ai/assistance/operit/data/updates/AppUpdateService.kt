package com.ai.assistance.operit.data.updates

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.ActivityLifecycleManager
import com.ai.assistance.operit.core.application.AppLauncherIdentity
import com.ai.assistance.operit.core.application.ForegroundServiceCompat
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.widget.OrbitWidgetAction
import com.ai.assistance.operit.widget.OrbitWidgetLaunch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps [AppUpdateDownload] going while the user is elsewhere or the screen is off, and shows how far it is. */
class AppUpdateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var following: Job? = null
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Operit:AppUpdate")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) AppUpdateDownload.cancel(this)
        else ForegroundServiceCompat.startForeground(this, AppUpdateNotification.PROGRESS,
            AppUpdateNotification.progress(this, AppUpdateDownload.state.value), ForegroundServiceCompat.buildTypes())
        following?.cancel()
        following = scope.launch {
            val showing = launch { show() }
            // Renewed for as long as it runs, however little there is to show; let go by itself otherwise.
            val awake = launch {
                while (true) {
                    wakeLock.acquire(WAKE_MS)
                    delay(WAKE_MS / 2)
                }
            }
            AppUpdateDownload.state.first { it?.running != true }
            showing.cancel()
            awake.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (wakeLock.isHeld) wakeLock.release()
            // Not when the next download has asked for it already.
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun show() {
        val manager = getSystemService(NotificationManager::class.java)
        AppUpdateDownload.state.filterNotNull().map { it to AppUpdateNotification.line(it) }
            .distinctUntilChanged { old, new -> old.second == new.second && old.first.version == new.first.version }
            .collect { (state, _) ->
                manager.notify(AppUpdateNotification.PROGRESS, AppUpdateNotification.progress(this, state))
                delay(SHOW_MS)
            }
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_CANCEL = "com.ai.assistance.operit.CANCEL_APP_UPDATE"
        private const val WAKE_MS = 10 * 60_000L
        private const val SHOW_MS = 1_000L

        internal fun start(context: Context) {
            // Without it the download still runs, only not for as long in the background.
            runCatching { ContextCompat.startForegroundService(context, Intent(context, AppUpdateService::class.java)) }
                .onFailure { AppLogger.w("AppUpdateService", "Could not start: ${it.message}") }
        }

        internal fun cancelIntent(context: Context): PendingIntent = PendingIntent.getService(context, 0,
            Intent(context, AppUpdateService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** What the status bar says about [AppUpdateDownload]. */
internal object AppUpdateNotification {
    const val PROGRESS = 0x0B20
    private const val RESULT = 0x0B21
    private const val CHANNEL = "orbit_app_update"
    /** Opened with this, the app goes on to the installer (see MainActivity). */
    const val INSTALL = "install"

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java).also {
            it.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH))
        }

    fun allowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        manager(context).getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    /** What is being done, and how much of it is here while it downloads. */
    fun line(state: AppUpdateDownload.State): String =
        listOfNotNull(state.message.ifEmpty { null }, state.percent?.let { "$it%" }).joinToString(" · ")

    fun progress(context: Context, state: AppUpdateDownload.State?): Notification {
        manager(context)
        val version = state?.version.orEmpty()
        val cancel = if (state?.phase == AppUpdateDownload.Phase.CHECKING) R.string.cancel else R.string.update_cancel_download
        return builder(context, title(context, version), state?.let(::line).orEmpty(), item = null)
            .setProgress(100, state?.percent ?: 0, state?.percent == null)
            .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(cancel), AppUpdateService.cancelIntent(context))
            .build()
    }

    fun title(context: Context, version: String): String =
        if (version.isEmpty()) context.getString(R.string.checking_updates)
        else context.getString(R.string.update_downloading_version, version)

    fun ready(context: Context, version: String) =
        tell(context, context.getString(R.string.update_ready, version), context.getString(R.string.update_ready_tap), INSTALL)

    fun failed(context: Context, reason: String) =
        tell(context, context.getString(R.string.update_not_finished), reason, item = null)

    fun clear(context: Context) = manager(context).cancel(RESULT)

    private fun tell(context: Context, title: String, text: String, item: String?) {
        if (allowed(context)) manager(context).notify(RESULT, builder(context, title, text, item).setAutoCancel(true).build())
        else if (ActivityLifecycleManager.getCurrentActivity() != null) Toast.makeText(context, title, Toast.LENGTH_LONG).show()
    }

    /** A tap opens the about page, where the update is shown. */
    private fun builder(context: Context, title: String, text: String, item: String?) = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(AppLauncherIdentity.notificationIcon(context)).setContentTitle(title).setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setContentIntent(PendingIntent.getActivity(context, 0,
            OrbitWidgetLaunch(OrbitWidgetAction.ABOUT, orbitId = null, itemId = item).intent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
}

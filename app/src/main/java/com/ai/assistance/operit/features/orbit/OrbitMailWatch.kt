package com.ai.assistance.operit.features.orbit

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.ui.main.MainActivity
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * Tells the user about new mail, when they turned that on. Every quarter of an hour (the shortest the
 * system allows, and a sleeping phone may stretch it) the inboxes are read; coming back to Orbit looks
 * too. Works the same for every service: not all mail servers can call when something arrives.
 */
internal object OrbitMailWatch {
    private const val TAG = "OrbitMailWatch"
    private const val WORK = "orbit_mail_watch"
    private const val PREFS = "orbit_mail_watch"
    private const val CHANNEL = "orbit_mail"
    private const val TAG_MAIL = "orbit-mail:"
    private const val TAG_UNSENT = "orbit-mail-unsent:"
    /** More new mails than this in one look are told as a number. */
    private const val EACH = 4
    private const val LOOK_AGAIN_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val switching = Mutex()
    private val looking = Mutex()
    private val version = MutableStateFlow(0)
    /** Changes with every setting here. */
    val changes: StateFlow<Int> = version.asStateFlow()
    /** The mail page is in front: nothing on it needs a notification. */
    @Volatile var pageInFront = false
    @Volatile private var lookedAt = 0L

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isOn(context: Context, orbitId: String): Boolean = prefs(context).getBoolean("on|$orbitId", false)

    /** Whether the user was asked once, or decided in the settings. */
    fun wasAsked(context: Context, orbitId: String): Boolean = prefs(context).contains("on|$orbitId")

    fun boxOn(context: Context, orbitId: String, box: String): Boolean = !prefs(context).getBoolean("off|$orbitId|$box", false)

    fun setBox(context: Context, orbitId: String, box: String, on: Boolean) {
        prefs(context).edit().apply { if (on) remove("off|$orbitId|$box") else putBoolean("off|$orbitId|$box", true) }.apply()
        version.value++
        syncSoon(context)
    }

    fun setOn(context: Context, orbitId: String, on: Boolean) {
        val app = context.applicationContext
        prefs(app).edit().putBoolean("on|$orbitId", on).apply()
        version.value++
        syncSoon(app)
    }

    /** Sets the regular look again, after something it depends on changed. */
    fun syncSoon(context: Context) {
        val app = context.applicationContext
        scope.launch { trySync(app) }
    }

    private suspend fun trySync(context: Context) {
        try {
            sync(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not set the mail check: ${e.javaClass.simpleName}")
        }
    }

    /** The Orbit is being deleted: its settings, its notifications and the regular look go. */
    suspend fun forget(context: Context, orbitId: String) {
        val prefs = prefs(context)
        prefs.edit().apply { prefs.all.keys.filter { it == "on|$orbitId" || it.startsWith("off|$orbitId|") }.forEach { remove(it) } }.apply()
        dismiss(context, orbitId)
        trySync(context)
    }

    /** The mailbox was disconnected: what was told about its mail goes too. */
    suspend fun boxRemoved(context: Context, orbitId: String, box: String) {
        prefs(context).edit().remove("off|$orbitId|$box").apply()
        version.value++
        dismiss(context) { it == "$TAG_MAIL$orbitId/" || it.startsWith("$TAG_MAIL$orbitId/$box/") }
        if (isOn(context, orbitId)) trySync(context)
    }

    /** The regular look is scheduled while the running Orbit has reminders on for a mailbox it has. */
    suspend fun sync(context: Context) = switching.withLock {
        val app = context.applicationContext
        val work = WorkManager.getInstance(app)
        val orbit = running(app)
        val on = orbit != null && isOn(app, orbit.id) && watched(app, orbit.id).isNotEmpty()
        if (on) work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<OrbitMailWatchWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
        else work.cancelUniqueWork(WORK)
    }

    private suspend fun running(context: Context) = OrbitPreferences.getInstance(context).current().active?.takeIf { !it.deleting }

    /** The mailboxes that are read for reminders. */
    private suspend fun watched(context: Context, orbitId: String): List<OrbitPostbox> =
        OrbitMailClient.boxes(context, orbitId).filter { !it.needsSignIn && boxOn(context, orbitId, it.id) }

    /** Orbit came to the front: looks when the last look is a while ago. */
    fun onForeground(context: Context) {
        val app = context.applicationContext
        scope.launch {
            if (prefs(app).all.none { it.key.startsWith("on|") && it.value == true }) return@launch
            // A mailbox may have been connected again meanwhile.
            trySync(app)
            if (lookedAt != 0L && SystemClock.elapsedRealtime() - lookedAt < LOOK_AGAIN_MS) return@launch
            runCatching { look(app) }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }
    }

    /** Reads the running Orbit's inboxes and tells about mail that came in. */
    suspend fun look(context: Context) = looking.withLock {
        val orbit = running(context)
        val boxes = if (orbit != null && isOn(context, orbit.id)) watched(context, orbit.id) else emptyList()
        if (orbit == null || boxes.isEmpty()) {
            // Paused or signed out since: the regular look stops until Orbit is opened with something to look at.
            trySync(context)
            return@withLock
        }
        // Nothing is read that could not be told.
        if (!notificationsOn(context)) return@withLock
        lookedAt = SystemClock.elapsedRealtime()
        val store = OrbitMailStore.of(context, orbit.id)
        val fresh = boxes.flatMap { box ->
            store.refresh(box, OrbitMailStore.Place(box.id, OrbitMailRoles.INBOX)).filter { it.unread && !it.quiet }
        }
        if (fresh.isEmpty()) return@withLock
        // Reading takes a while: reminders may be off by now, Orbit paused, or the mailbox gone.
        val still = watched(context, orbit.id).mapTo(HashSet()) { it.id }
        val told = fresh.filter { it.box in still }
        if (told.isNotEmpty() && running(context)?.id == orbit.id && isOn(context, orbit.id) && !pageInFront) {
            tell(context, orbit.id, told.sortedByDescending { it.date })
        }
    }

    // ---- notifications ----

    fun notificationsOn(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun manager(context: Context): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.orbit_mail_channel), NotificationManager.IMPORTANCE_DEFAULT))
        return manager.takeIf { notificationsOn(context) }
    }

    /** With the app lock on, a notification says only that there is something. */
    private fun hides(context: Context): Boolean =
        runCatching { OrbitPreferences.getInstance(context).loadedSettingsBlocking() }.getOrNull()?.appLock != false

    /** Mail is the user's own, not something Orbit says: an envelope stands for it, not Orbit's picture. */
    private fun builder(context: Context, title: String, text: String, open: PendingIntent) = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat_mail).setContentTitle(title).setContentText(text)
        .setLargeIcon(ContextCompat.getDrawable(context, R.drawable.ic_mail_notice)?.toBitmap(192, 192))
        .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_EMAIL)

    private fun tell(context: Context, orbitId: String, mails: List<OrbitMailItem>) {
        val manager = manager(context) ?: return
        val hidden = hides(context)
        if (hidden || mails.size > EACH) {
            val title = context.resources.getQuantityString(R.plurals.orbit_mail_new_count, mails.size, mails.size)
            val text = if (hidden) context.getString(R.string.orbit_mail_new_hidden)
                else mails.take(6).joinToString("\n") { OrbitMailClient.nameOf(it.from) + "：" + subject(context, it) }
            manager.notify("$TAG_MAIL$orbitId/", 0, builder(context, title, text, openIntent(context, orbitId, null)).build())
            return
        }
        // Oldest first, so the newest ends up on top.
        mails.reversed().forEach { mail ->
            val text = listOf(subject(context, mail), mail.preview).filter { it.isNotBlank() }.joinToString("\n")
            manager.notify("$TAG_MAIL$orbitId/${mail.key}", 0, builder(context, OrbitMailClient.nameOf(mail.from), text, openIntent(context, orbitId, mail))
                .setWhen(mail.date).setShowWhen(true).build())
        }
    }

    private fun subject(context: Context, mail: OrbitMailItem) = mail.subject.ifBlank { context.getString(R.string.orbit_mail_no_subject) }

    /** A mail did not go out, or may not have, while the page was not in front. */
    fun tellUnsent(context: Context, orbitId: String, entry: OrbitMailOutbox.Entry, unknown: Boolean) {
        if (pageInFront) return
        val manager = manager(context) ?: return
        val title = context.getString(if (unknown) R.string.orbit_mail_unknown_title else R.string.orbit_mail_unsent_title)
        val text = if (hides(context)) context.getString(R.string.orbit_mail_unsent_hidden)
            else entry.subject.ifBlank { context.getString(R.string.orbit_mail_no_subject) }
        manager.notify("$TAG_UNSENT$orbitId/${entry.id}", 0, builder(context, title, text, openIntent(context, orbitId, null)).build())
    }

    /** The page of [orbitId] is open and shows what its notifications tell: they have done their work. */
    fun dismiss(context: Context, orbitId: String) =
        dismiss(context) { it.startsWith("$TAG_UNSENT$orbitId/") || it.startsWith("$TAG_MAIL$orbitId/") }

    private fun dismiss(context: Context, which: (String) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.activeNotifications.filter { it.tag?.let(which) == true }.forEach { manager.cancel(it.tag, it.id) }
        }
    }

    const val ACTION_OPEN = "com.ai.assistance.operit.OPEN_ORBIT_MAIL"
    const val EXTRA_ORBIT = "orbit_mail_orbit"
    const val EXTRA_BOX = "orbit_mail_box"
    const val EXTRA_MAIL = "orbit_mail_id"

    private fun openIntent(context: Context, orbitId: String, mail: OrbitMailItem?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN
            // The data keeps each notification's intent apart.
            data = Uri.parse("operit://orbit-mail/" + Uri.encode(orbitId + "/" + mail?.key.orEmpty()))
            putExtra(EXTRA_ORBIT, orbitId)
            mail?.let { putExtra(EXTRA_BOX, it.box); putExtra(EXTRA_MAIL, it.id) }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** Looks for new mail in the background while reminders are on. */
class OrbitMailWatchWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // No stored data is opened while the app migrates or restores; the next look comes soon.
        if (OperitApplication.initializeMainApplication(applicationContext) !=
            OperitApplication.MainApplicationInitResult.Initialized) return Result.success()
        return try {
            OrbitMailWatch.look(applicationContext)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitMailWatch", "Could not look for new mail: ${e.javaClass.simpleName}")
            Result.success()
        }
    }
}

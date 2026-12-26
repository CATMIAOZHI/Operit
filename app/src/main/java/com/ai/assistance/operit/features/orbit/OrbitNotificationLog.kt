package com.ai.assistance.operit.features.orbit

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Logs when a message notification was handed to the system, when the system had it, and why one was
 * left out, so a late notification can be told apart from a late reply. Never logs what it says.
 */
object OrbitNotificationLog {
    private const val TAG = "OrbitNotify"
    /** How the tags of Orbit's two kinds of message notifications start: a reply, and what it says on its own. */
    const val REPLY_TAG = "ai_reply:"
    const val SAID_TAG = "orbit:said-"
    /** Waits between looks at the system's list; nearly always the first look finds it. */
    private val LOOKS_MS = longArrayOf(150, 850, 4_000, 15_000)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun skipped(chatId: String?, why: String) {
        AppLogger.d(TAG, "Not posted for chat $chatId: $why")
    }

    /** Posts [notification] and logs what becomes of it. */
    fun post(manager: NotificationManager, tag: String, id: Int, notification: Notification) {
        // The system stamps a notification when it takes it; an older one with the same tag has an earlier stamp.
        val before = System.currentTimeMillis()
        val started = SystemClock.elapsedRealtime()
        manager.notify(tag, id, notification)
        scope.launch {
            val importance = runCatching { manager.getNotificationChannel(notification.channelId)?.importance }.getOrNull()
            AppLogger.d(TAG, "Handed to the system: $tag, channel ${notification.channelId}, importance $importance")
            for (wait in LOOKS_MS) {
                delay(wait)
                val listed = runCatching {
                    manager.activeNotifications.any { it.tag == tag && it.id == id && it.postTime >= before }
                }.getOrDefault(false)
                if (listed) {
                    AppLogger.d(TAG, "The system had it within ${SystemClock.elapsedRealtime() - started} ms: $tag")
                    return@launch
                }
            }
            AppLogger.w(TAG, "The system does not list it after ${SystemClock.elapsedRealtime() - started} ms " +
                "(dismissed already, or held back): $tag")
        }
    }

    /**
     * The system passed [sbn] on to its listeners, as it does to the status bar. Heard only with the
     * notification access the user may have given Orbit.
     */
    fun passedOn(sbn: StatusBarNotification) {
        val tag = sbn.tag ?: return
        if (!tag.startsWith(REPLY_TAG) && !tag.startsWith(SAID_TAG)) return
        AppLogger.d(TAG, "Passed on to the status bar ${System.currentTimeMillis() - sbn.postTime} ms after the system took it: $tag")
    }
}

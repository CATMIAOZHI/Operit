package com.ai.assistance.operit.services.notification

import android.app.Notification
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.ai.assistance.operit.core.tools.NotificationData
import com.ai.assistance.operit.features.orbit.OrbitNotificationHistory
import com.ai.assistance.operit.util.AppLogger

object OperitNotificationStore {
    private data class Entry(
        val key: String,
        val packageName: String,
        val text: String,
        val timestamp: Long,
        val isOngoing: Boolean
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    /** True while the listener is bound; the store is only in memory and empty before that. */
    @Volatile
    var connected = false

    private fun keyOf(sbn: StatusBarNotification) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        sbn.key
    } else {
        "${sbn.packageName}:${sbn.id}:${sbn.tag ?: ""}"
    }

    private fun entryOf(sbn: StatusBarNotification): Entry {
        val notification = sbn.notification
        return Entry(
            key = keyOf(sbn),
            packageName = sbn.packageName ?: "",
            text = extractText(notification),
            timestamp = sbn.postTime,
            isOngoing = sbn.isOngoing || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        )
    }

    /**
     * The tray as the system has it now, in place of what was kept: removals while the listener was
     * away were never told, so those entries would otherwise stay.
     */
    fun replaceAll(active: List<StatusBarNotification>) {
        val fresh = active.sortedBy { it.postTime }.takeLast(200).map(::entryOf)
        synchronized(lock) {
            entries.clear()
            fresh.forEach { entries[it.key] = it }
        }
    }

    fun upsert(sbn: StatusBarNotification) {
        val entry = entryOf(sbn)
        synchronized(lock) {
            entries[entry.key] = entry
            if (entries.size > 200) {
                val toRemove = entries.entries.iterator().next().key
                entries.remove(toRemove)
            }
        }
    }

    fun remove(sbn: StatusBarNotification) {
        val key = keyOf(sbn)
        synchronized(lock) {
            entries.remove(key)
        }
    }

    fun snapshot(limit: Int, includeOngoing: Boolean): List<NotificationData.Notification> {
        val safeLimit = limit.coerceAtLeast(0)

        synchronized(lock) {
            return entries.values
                .asSequence()
                .filter { includeOngoing || !it.isOngoing }
                .sortedByDescending { it.timestamp }
                .take(safeLimit)
                .map {
                    NotificationData.Notification(
                        packageName = it.packageName,
                        text = it.text,
                        timestamp = it.timestamp
                    )
                }
                .toList()
        }
    }

    private fun extractText(notification: Notification): String {
        val parts = ArrayList<String>(4)
        val extras = notification.extras

        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isNotBlank()) parts.add(title)

        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (text.isNotBlank()) parts.add(text)

        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        if (bigText.isNotBlank()) parts.add(bigText)

        val lines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        lines?.forEach { cs ->
            val line = cs?.toString()?.trim().orEmpty()
            if (line.isNotBlank()) parts.add(line)
        }

        val merged = parts.distinct().joinToString("\n").trim()
        if (merged.isNotBlank()) return merged

        val ticker = notification.tickerText?.toString()?.trim().orEmpty()
        return ticker
    }
}

class OperitNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        OrbitNotificationHistory.listenerConnected()
        val active = try {
            activeNotifications?.toList().orEmpty()
        } catch (e: Exception) {
            AppLogger.w("OperitNotificationListener", "Could not read the notifications in the tray: ${e.message}")
            emptyList()
        }
        // The tray is complete before anyone reads it as connected.
        OperitNotificationStore.replaceAll(active)
        OperitNotificationStore.connected = true
        active.forEach { OrbitNotificationHistory.record(this, it) }
    }

    override fun onListenerDisconnected() {
        OperitNotificationStore.connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        OperitNotificationStore.upsert(sbn)
        OrbitNotificationHistory.record(this, sbn)
        if (sbn.packageName == packageName) com.ai.assistance.operit.features.orbit.OrbitNotificationLog.passedOn(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        OperitNotificationStore.remove(sbn)
        OrbitNotificationHistory.removed(sbn)
    }
}

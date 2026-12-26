package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.OrbitNotificationEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import java.time.Instant
import java.time.ZoneId
import java.time.LocalTime

internal object OrbitDeliveryPolicy {
    /**
     * [policy] as it holds for [task]: only what Orbit does by itself keeps the reports' spacing, so it
     * never crowds the chat. A task the user scheduled is told as soon as it can be.
     */
    fun of(policy: OrbitNotificationEntity, task: OrbitTaskEntity?): OrbitNotificationEntity =
        if (task != null && OrbitRoutines.isRoutine(task)) policy else policy.copy(intervalMinutes = 0)

    /**
     * [graceMs]: how long after the digest time something still counts as that morning's. A task
     * coming due right at the digest time is queued a moment later; with a grace it goes that
     * morning instead of the next.
     */
    fun nextAllowed(policy: OrbitNotificationEntity, createdAt: Long, digest: Boolean, now: Long,
        zone: ZoneId = ZoneId.systemDefault(), graceMs: Long = 0L): Long {
        var due = maxOf(now, policy.lastDeliveredAt + policy.intervalMinutes * 60_000L)
        if (digest) {
            val created = Instant.ofEpochMilli(createdAt).atZone(zone)
            var morning = created.toLocalDate().atTime(LocalTime.ofSecondOfDay(policy.digestMinute * 60L)).atZone(zone)
            val at = morning.toInstant().toEpochMilli()
            if (if (graceMs > 0) at + graceMs <= createdAt else at <= createdAt) morning = morning.plusDays(1)
            due = maxOf(due, morning.toInstant().toEpochMilli())
        }
        if (!policy.quietEnabled || policy.quietStart == policy.quietEnd) return due
        val date = Instant.ofEpochMilli(due).atZone(zone)
        val minute = date.hour * 60 + date.minute
        val overnight = policy.quietStart > policy.quietEnd
        val quiet = if (overnight) minute >= policy.quietStart || minute < policy.quietEnd
            else minute in policy.quietStart until policy.quietEnd
        if (!quiet) return due
        var end = date.toLocalDate().atTime(LocalTime.ofSecondOfDay(policy.quietEnd * 60L)).atZone(zone)
        if (overnight && minute >= policy.quietStart) end = end.plusDays(1)
        // When the clocks go back, the end time happens twice; inside the repeated hour the first one
        // has already passed, so quiet lasts until the second.
        if (end.toInstant().toEpochMilli() <= due) end = end.withLaterOffsetAtOverlap()
        return end.toInstant().toEpochMilli()
    }
}

package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.OrbitNotificationEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitDeliveryPolicyTest {
    private val zone = ZoneId.of("Asia/Taipei")
    private fun at(value: String) = ZonedDateTime.parse(value).toInstant().toEpochMilli()

    @Test fun `quiet night delays until morning rather than repeatedly waking`() {
        val now = at("2026-10-16T23:00:00+08:00")
        assertEquals(at("2026-10-17T08:00:00+08:00"), OrbitDeliveryPolicy.nextAllowed(
            OrbitNotificationEntity("orbit", quietEnabled = true), now, false, now, zone))
    }

    @Test fun `digest and frequency both constrain delivery`() {
        val created = at("2026-10-16T10:00:00+08:00")
        val now = at("2026-10-17T09:00:00+08:00")
        assertEquals(at("2026-10-17T09:10:00+08:00"), OrbitDeliveryPolicy.nextAllowed(
            OrbitNotificationEntity("orbit", lastDeliveredAt = at("2026-10-17T08:55:00+08:00")),
            created, true, now, zone))
    }

    @Test fun `quiet hours use wall time across daylight saving`() {
        val now = at("2026-03-08T01:00:00-05:00")
        assertEquals(at("2026-03-08T08:00:00-04:00"), OrbitDeliveryPolicy.nextAllowed(
            OrbitNotificationEntity("orbit", quietEnabled = true), now, false, now, ZoneId.of("America/New_York")))
    }

    @Test fun `only Orbit's own routines wait after it spoke, the user's tasks do not`() {
        val now = at("2026-10-17T14:00:00+08:00")
        val policy = OrbitNotificationEntity("orbit", lastDeliveredAt = now - 60_000L)
        fun task(id: String) = OrbitTaskEntity(
            id = id, orbitId = "orbit", chatId = "chat", title = "Task", instruction = "",
            kind = "ASSIST", source = "", intervalMinutes = 60, dailyMinute = 0, notifyPolicy = "ALWAYS",
            state = "ACTIVE", version = 1, nextRunAt = 1, lastObservation = "", lastFingerprint = "",
            createdAt = 0, updatedAt = 0,
        )
        fun due(task: OrbitTaskEntity?) = OrbitDeliveryPolicy.nextAllowed(OrbitDeliveryPolicy.of(policy, task), now, false, now, zone)
        assertEquals(now, due(task("the user's own")))
        assertEquals(now + 14 * 60_000L, due(task(OrbitRoutines.proactiveScanId("orbit"))))
        assertEquals(now + 14 * 60_000L, due(task(OrbitRoutines.feedId("orbit"))))
    }

    @Test fun `inside the repeated hour when clocks go back, quiet lasts until the second end time`() {
        // 02:15 after the switch back; the first 02:30 (summer time) was 45 minutes ago.
        val now = at("2026-10-25T02:15:00+01:00")
        assertEquals(at("2026-10-25T02:30:00+01:00"), OrbitDeliveryPolicy.nextAllowed(
            OrbitNotificationEntity("orbit", quietEnabled = true, quietStart = 22 * 60, quietEnd = 2 * 60 + 30),
            now, false, now, ZoneId.of("Europe/Berlin")))
    }

    @Test fun `a task due right at the digest time wakes that morning, a report waits a day`() {
        val policy = OrbitNotificationEntity("orbit")
        for (queued in listOf("2026-10-17T09:00:00+08:00", "2026-10-17T09:00:00.500+08:00")) {
            val created = at(queued)
            assertEquals(created, OrbitDeliveryPolicy.nextAllowed(policy, created, true, created, zone, graceMs = 15 * 60_000L))
            assertEquals(at("2026-10-18T09:00:00+08:00"), OrbitDeliveryPolicy.nextAllowed(policy, created, true, created, zone))
        }
        val afternoon = at("2026-10-17T14:00:00+08:00")
        assertEquals(at("2026-10-18T09:00:00+08:00"),
            OrbitDeliveryPolicy.nextAllowed(policy, afternoon, true, afternoon, zone, graceMs = 15 * 60_000L))
    }
}

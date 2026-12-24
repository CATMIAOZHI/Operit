package com.ai.assistance.operit.features.orbit

/** What set off a run of a task, read from the key of its event (made in OrbitTaskDao). */
internal enum class OrbitRunTrigger {
    SCHEDULE,
    /** "Run now", by the user or by Orbit. */
    MANUAL,
    PLACE,
    /** The user answered what the task had asked. */
    USER_ANSWER,
    /** Another task finished; see [runBefore]. */
    AFTER_TASK;

    companion object {
        private const val AFTER = ":completed:"

        fun of(eventId: String): OrbitRunTrigger = when {
            AFTER in eventId -> AFTER_TASK
            ":manual:" in eventId -> MANUAL
            ":geofence:" in eventId -> PLACE
            ":user-input" in eventId -> USER_ANSWER
            else -> SCHEDULE
        }

        /** The run whose end set off the event [eventId]; null when something else did. */
        fun runBefore(eventId: String): String? = eventId.substringAfter(AFTER, "").substringBefore(":quota-retry:").ifEmpty { null }
    }
}

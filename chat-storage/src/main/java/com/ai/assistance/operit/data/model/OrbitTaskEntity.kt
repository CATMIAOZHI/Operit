package com.ai.assistance.operit.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

/** Orbit IDs live in preferences; deletion is coordinated by the application, not a cross-store FK. */
@Entity(tableName = "orbit_tasks", indices = [Index("orbitId")])
data class OrbitTaskEntity(
    @PrimaryKey val id: String,
    val orbitId: String,
    val chatId: String,
    val title: String,
    val instruction: String,
    /** URL_CHANGE, ASSIST, DAILY or internal ONCE check-in. */
    val kind: String,
    val source: String,
    val intervalMinutes: Int,
    val dailyMinute: Int,
    /** CHANGES, ALWAYS or DIGEST. */
    val notifyPolicy: String,
    /** ACTIVE, PAUSED, WAITING_USER, VERIFY, CANCELLED, DONE. */
    val state: String,
    val version: Long,
    val nextRunAt: Long,
    val lastObservation: String,
    val lastFingerprint: String,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "'INTERVAL'") val scheduleMode: String = "INTERVAL",
    @ColumnInfo(defaultValue = "''") val goalId: String = "",
    @ColumnInfo(defaultValue = "''") val triggerTaskId: String = "",
    @ColumnInfo(defaultValue = "''") val sourceArtifactVersionId: String = "",
    /** Day rule for WEEKLY ("1,3,5"), MONTHLY ("15") and YEARLY ("12-03"); empty otherwise. */
    @ColumnInfo(defaultValue = "''") val calendarRule: String = "",
    /** Per-run time limit in minutes; 0 uses the default. */
    @ColumnInfo(defaultValue = "0") val timeoutMinutes: Int = 0,
    /**
     * False (the default): when due, Orbit is woken in its own chat and handles it there. True: a
     * background subagent does the work and hands its result to Orbit, which then tells the user.
     */
    @ColumnInfo(defaultValue = "0") val useSubagent: Boolean = false,
    /** DEFAULT follows the execution lane (alignment always uses main); MAIN or ASSISTANT overrides it. */
    @ColumnInfo(defaultValue = "'DEFAULT'") val modelRole: String = "DEFAULT",
)

/** The columns of a task that decide which of its Orbit's models it uses. */
data class OrbitTaskModelFields(
    val source: String,
    val useSubagent: Boolean,
    val modelRole: String,
)

/** Where a task stands in a list: newest first, ties by id. */
data class OrbitTaskKey(
    val id: String,
    val createdAt: Long,
)

/** A reading watch, just what tells which book it follows and whether it checks on its own. */
data class OrbitReadingWatchRow(
    val id: String,
    val source: String,
    val state: String,
    val version: Long,
    val scheduleMode: String,
    val goalId: String,
    /** The state of [goalId]'s goal; "" when there is none. */
    val goalState: String,
)

@Entity(tableName = "orbit_events", indices = [Index("taskId"), Index("sourceRunId")])
data class OrbitEventEntity(
    /** Stable key: task + definition version + scheduled time, or explicit request id. */
    @PrimaryKey val id: String,
    val taskId: String,
    val taskVersion: Long,
    val dueAt: Long,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "''") val sourceRunId: String = "",
)

@Entity(tableName = "orbit_runs", indices = [Index(value = ["eventId"], unique = true), Index("taskId"),
    Index(value = ["taskId", "startedAt"])])
data class OrbitRunEntity(
    @PrimaryKey val id: String,
    val eventId: String,
    val taskId: String,
    val taskVersion: Long,
    /** RUNNING, COMPLETED, FAILED, CANCELLED. */
    val state: String,
    val owner: String,
    val generation: Long,
    /** Both elapsed time and wall time are used; a reboot invalidates the previous elapsed clock. */
    val bootId: String,
    val leaseUntilElapsed: Long,
    val leaseUntilWall: Long,
    /** Empty until a bounded source read was persisted. */
    val sourceText: String,
    val fingerprint: String,
    val hasSource: Boolean,
    val observation: String,
    val error: String,
    val startedAt: Long,
    val finishedAt: Long,
    /** Why this run messaged the user or stayed quiet; empty for older runs. */
    @ColumnInfo(defaultValue = "''") val decision: String = "",
    /** A saved hand-off is not completion; a dead process must surface the unfinished work. */
    @ColumnInfo(defaultValue = "''") val handoffTurnId: String = "",
) {
    companion object {
        /**
         * The decision of a check whose source had not changed. The app words it for the user, and
         * keeps these routine runs out of the activity list so real results are not crowded out.
         */
        const val UNCHANGED = "@unchanged"

        /** A check skipped because its source was not ready yet (the notification listener still binding). */
        const val SKIPPED = "@skipped"

        /** Handed to Orbit in its chat; that chat turn is the record, so the run stays off the activity list. */
        const val IN_CHAT = "@in_chat"

        /**
         * How a watch script's quiet check (nothing worth waking Orbit for) begins its decision: the start of
         * the app string orbit_hook_silent in each language, which must stay the same. Kept out of the activity list.
         */
        const val HOOK_QUIET_ZH = "脚本判断这次不用叫醒 Orbit"
        const val HOOK_QUIET_EN = "The script decided not to wake Orbit"
    }
}

@Entity(tableName = "orbit_deliveries", indices = [Index(value = ["runId"], unique = true), Index("taskId"),
    Index(value = ["orbitId", "state", "expiresAt"]), Index(value = ["orbitId", "decidedAt"])])
data class OrbitDeliveryEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val taskId: String,
    val taskVersion: Long,
    val orbitId: String,
    val chatId: String,
    val title: String,
    val body: String,
    val createdAt: Long,
    /** PENDING, HANDING, SENT, CANCELLED; only a completed chat turn counts as SENT. */
    val state: String,
    val messageId: Long?,
    val messageTimestamp: Long?,
    val notificationSent: Boolean,
    /** One matter, one key: the same news in other words is still a repeat (Muse's opportunity_key). */
    @ColumnInfo(defaultValue = "''") val opportunityKey: String = "",
    /** Wall time after which the item is moot and is never told; 0 when it does not run out. */
    @ColumnInfo(defaultValue = "0") val expiresAt: Long = 0,
    /** "regular", or "high" for what is truly time-sensitive or risks something that cannot be undone. */
    @ColumnInfo(defaultValue = "'regular'") val priority: String = "regular",
    /** What the draft rests on (message ids, sources, links), for Orbit's check before telling. */
    @ColumnInfo(defaultValue = "''") val evidence: String = "",
    /** Orbit's call in the chat: [SEND], [SKIP], [UNREGISTERED] when it never made one, or empty while undecided. */
    @ColumnInfo(defaultValue = "''") val verdict: String = "",
    /** One of the fixed send or skip reasons; empty for [UNREGISTERED]. */
    @ColumnInfo(defaultValue = "''") val verdictReason: String = "",
    /** Why, in Orbit's words: what it checked. Answers "why did you send me this?". */
    @ColumnInfo(defaultValue = "''") val verdictNote: String = "",
    @ColumnInfo(defaultValue = "0") val decidedAt: Long = 0,
    /** How a sent item was put to the user: one of [FORMATS]; empty for skips and older items. */
    @ColumnInfo(defaultValue = "''") val presentation: String = "",
    /** What the user did with a sent item: one of [RESPONSES], or empty while nothing is known. */
    @ColumnInfo(defaultValue = "''") val userResponse: String = "",
    /** The user's answer in Orbit's words, for the item's record. */
    @ColumnInfo(defaultValue = "''") val userResponseNote: String = "",
    @ColumnInfo(defaultValue = "0") val respondedAt: Long = 0,
    @ColumnInfo(defaultValue = "''") val handoffTurnId: String = "",
    @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    @ColumnInfo(defaultValue = "0") val retryAt: Long = 0,
) {
    companion object {
        const val SEND = "send"
        const val SKIP = "skip"
        /** Orbit spoke without registering the item: no call was made, and it counts as not sent. */
        const val UNREGISTERED = "unregistered"
        /** The item ran out before it was handed to Orbit. */
        const val EXPIRED = "expired"
        /**
         * Handed to Orbit, but the app stopped before the turn was recorded as finished: Orbit may
         * already have told it, so the next hand-off asks it to check the chat first.
         */
        const val INTERRUPTED = "interrupted"
        const val TEXT = "text"
        const val OPTIONS = "options"
        /** Plain message, reply options, a map card, a list card, or a saved piece of work. */
        val FORMATS = listOf(TEXT, OPTIONS, "map_widget", "list_widget", "artifact")
        /** Took it up / turned it down / had already handled it themselves / something else. */
        val RESPONSES = setOf("accepted", "declined", "already_done", "other")
    }
}

package com.ai.assistance.operit.features.orbit

import android.content.Context
import androidx.room.withTransaction
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class OrbitTaskRepository(
    private val context: Context,
    /** Only a committed write, never an unchanged request or a replay of a create. */
    private val onTaskSaved: suspend (id: String, title: String) -> Unit = { _, _ -> },
) {
    val dao = AppDatabase.getDatabase(context).orbitTaskDao()

    /** Calendar tasks follow local time; elapsed intervals and one-off deadlines keep their instant. */
    suspend fun refreshCalendarTimeZone(orbitId: String): Boolean = calendarZoneLock.withLock {
        val prefs = context.getSharedPreferences("orbit_task_timezones", Context.MODE_PRIVATE)
        val zone = java.util.TimeZone.getDefault().id
        val previous = prefs.getString(orbitId, null)
        val pendingKey = "$orbitId:pending"
        val pending = prefs.getStringSet(pendingKey, emptySet()).orEmpty()
        val changed = previous != zone
        if (!changed && pending.isEmpty()) return@withLock false
        val deferred = mutableSetOf<String>()
        var refreshed = false
        if (previous != null) {
            val now = System.currentTimeMillis()
            AppDatabase.getDatabase(context).withTransaction {
                for (task in dao.tasks(orbitId)) {
                    if (!changed && task.id !in pending) continue
                    if (task.state != "ACTIVE" || (task.scheduleMode != "DAILY" &&
                            task.scheduleMode !in OrbitCalendarSchedule.modes && task.kind != "DAILY")) continue
                    // Claims use the same database transaction boundary: never invalidate a live run.
                    if (dao.runningCount(task.id) > 0) {
                        // It may later defer without completing, leaving its old calendar occurrence.
                        deferred += task.id
                        continue
                    }
                    val eventId = "${task.id}:${task.version}:${task.nextRunAt}"
                    if (dao.eventRun(eventId) != null) continue
                    // Only the unstarted calendar occurrence moves; manual requests and saved
                    // deliveries keep their identity and do not lose the task version they belong to.
                    dao.deleteEvent(eventId)
                    dao.updateTask(task.copy(nextRunAt = nextAt(task, now), updatedAt = now))
                    refreshed = true
                }
            }
        }
        prefs.edit().putString(orbitId, zone).putStringSet(pendingKey, deferred).commit()
        refreshed || (changed && previous != null)
    }

    suspend fun executionRecord(taskId: String, excludeRun: String = ""): String {
        val run = dao.previousRun(taskId, excludeRun) ?: return ""
        return runRecord(run)
    }

    /** One run's transcript: the hidden chat it ran in and any subagents it started; empty when it used none. */
    suspend fun runRecord(taskId: String, runId: String): String =
        dao.runOfTask(taskId, runId)?.let { runRecord(it) }.orEmpty()

    /**
     * One block of a run's record as the task page shows it: a chat's heading, a gap note, or one
     * message. A [cut] message lost its start, maybe the opening of a code block, so it is shown as written.
     */
    data class RecordPart(val label: String, val text: String, val cut: Boolean = false)

    /**
     * The same record as [runRecord], cut to the same length, in parts: each message is its own
     * part, so a code block one message leaves open does not run on into the next.
     */
    suspend fun runRecordParts(taskId: String, runId: String): List<RecordPart> {
        val run = dao.runOfTask(taskId, runId) ?: return emptyList()
        return recordChats(run) { chat ->
            val parts = mutableListOf(RecordPart(chat.heading, ""))
            // Newest messages first, until the chat's share of the record is used up.
            var left = chat.budget
            // A message read only in part says so as well.
            var cut = chat.messages.any { it.clipped }
            val kept = mutableListOf<RecordPart>()
            for ((sender, content, clipped) in chat.messages.asReversed()) {
                // The sender's line counts toward the share as well.
                val room = left - "$sender:\n".length
                if (room <= 0) { cut = true; break }
                val partial = content.length > room
                if (partial) cut = true
                kept += RecordPart("$sender:", if (partial) content.takeLast(room) else content, cut = partial || clipped)
                left = room - content.length - 2
            }
            if (cut || chat.dropped) parts += RecordPart("[Earlier content omitted]", "")
            parts + kept.asReversed()
        }.flatten()
    }

    /** A chat's newest messages, oldest first, as many as its share of the record can show; [dropped] when older ones were left out. */
    private class RecordChat(
        val heading: String, val budget: Int,
        val messages: List<com.ai.assistance.operit.data.dao.OrbitRecordMessage>, val dropped: Boolean,
    )

    /** Each chat of a run, read and cut one at a time and handed to [each], so only one chat's messages are held. */
    private suspend fun <T> recordChats(run: com.ai.assistance.operit.data.model.OrbitRunEntity, each: (RecordChat) -> T): List<T> {
        val bindings = dao.bindings(run.id, run.generation).sortedWith(
            compareBy<com.ai.assistance.operit.data.model.OrbitTaskChatEntity> { it.chatId != it.rootChatId }.thenBy { it.chatId })
        if (bindings.isEmpty()) return emptyList()
        // Every child gets space: a child's external operation may never have reached its parent.
        val perChat = (20_000 / bindings.size - 150).coerceAtLeast(200)
        return bindings.map { binding ->
            // Newest first, kept only until the share is more than full: older messages could not show.
            val kept = ArrayList<com.ai.assistance.operit.data.dao.OrbitRecordMessage>()
            var length = 0
            var dropped = false
            for (message in dao.executionSource(binding.chatId)) {
                if (length > perChat + 2) { dropped = true; break }
                // A record from before the alignment steps were reworded may still carry old wording.
                val content = OrbitRoutines.withoutRetiredWording(
                    com.ai.assistance.operit.util.ChatUtils.removeThinkingContent(message.content))
                kept += message.copy(content = content)
                length += message.sender.length + 2 + content.length + 2
            }
            kept.reverse()
            each(RecordChat("[${if (binding.chatId == binding.rootChatId) "root" else "child"} ${binding.chatId}]", perChat, kept, dropped))
        }
    }

    private suspend fun runRecord(run: com.ai.assistance.operit.data.model.OrbitRunEntity): String =
        recordChats(run) { chat ->
            // The sender has a line of its own, so a message that opens with a heading or a list keeps it.
            val body = chat.messages.joinToString("\n\n") { "${it.sender}:\n${it.content}" }
            chat.heading + "\n" +
                (if (chat.dropped || body.length > chat.budget) "[Earlier content omitted]\n" else "") + body.takeLast(chat.budget)
        }.joinToString("\n\n")

    suspend fun create(
        orbit: OrbitProfile, title: String, instruction: String, source: String,
        intervalMinutes: Int, notifyPolicy: String, requestId: String, kind: String = "URL_CHANGE",
        scheduleMode: String = if (kind in setOf("ASSIST", OrbitGeofence.KIND)) "ONCE" else "INTERVAL",
        goalId: String = "", triggerTaskId: String = "", sourceArtifactVersionId: String = "",
        runAt: Long? = null, dailyMinute: Int = 0, calendarRule: String = "",
        timeoutMinutes: Int = 0, chatId: String? = null, useSubagent: Boolean = false,
        modelRole: String = OrbitModels.DEFAULT,
        /** The chat was picked by name (chat_id), so it must also be an open, unarchived chat. */
        chosenChat: Boolean = false,
    ): OrbitTaskEntity {
        OrbitModels.checkedRole(modelRole)
        checkTaskFields(title, instruction, intervalMinutes, notifyPolicy, dailyMinute)
        require(kind in setOf("URL_CHANGE", "ASSIST", OrbitWatchSources.KIND, OrbitGeofence.KIND)) { "kind must be URL_CHANGE, ASSIST, WATCH or GEOFENCE" }
        checkLocationSchedule(kind, scheduleMode, runAt)
        val modes = setOf("ONCE", "INTERVAL", "EVENT", "DAILY") + OrbitCalendarSchedule.modes
        require(scheduleMode in modes) { "schedule_mode must be one of ${modes.joinToString()}" }
        checkTimeout(timeoutMinutes)
        require(runAt == null || scheduleMode == "ONCE") { "run_at only works with schedule_mode ONCE" }
        val rule = checkedRule(scheduleMode, calendarRule)
        checkSource(kind, source)
        val latest = OrbitPreferences.getInstance(context).current().orbits.firstOrNull { it.id == orbit.id && !it.deleting }
        checkNotNull(latest)
        val reportChatId = chatId ?: latest.chatId
        require(reportChatId in latest.talkChatIds) { "Reports can only go to this Orbit's chats" }
        val id = UUID.nameUUIDFromBytes("${orbit.id}:$requestId".toByteArray()).toString()
        dao.task(id)?.let { return it }
        if (kind == OrbitWatchSources.KIND && OrbitReadingWatch.isReading(source)) {
            require(scheduleMode != "EVENT") { "A reading watch checks on its own; leave schedule_mode out" }
            // Asks Legado, so before the shared gate; a retry of a saved request returned above.
            OrbitReadingWatch.requireOnShelf(context, orbit.id, source)
        }
        val now = System.currentTimeMillis()
        val firstRun = if (kind == OrbitGeofence.KIND) 0L else when (scheduleMode) {
            "ONCE" -> maxOf(runAt ?: now, now)
            "DAILY" -> now + OrbitCompanion.delayUntilNextCheckIn(now, dailyMinute)
            in OrbitCalendarSchedule.modes -> OrbitCalendarSchedule.next(scheduleMode, rule, dailyMinute, now)
            else -> now
        }
        val task = OrbitTaskEntity(id, orbit.id, reportChatId, title.trim(), instruction.trim(),
            kind, source, intervalMinutes, dailyMinute, notifyPolicy,
            if (kind == OrbitWatchSources.KIND && OrbitWatchSources.isScript(source)) "PAUSED" else "ACTIVE", 1, firstRun,
            "", "", now, now, scheduleMode, goalId, triggerTaskId, sourceArtifactVersionId, rule, timeoutMinutes,
            useSubagent = useSubagent, modelRole = modelRole)
        val inserted = OrbitExecutionGate.serialized {
            val current = OrbitPreferences.getInstance(context).current().orbits.firstOrNull { it.id == orbit.id && !it.deleting }
            checkNotNull(current) { "This Orbit no longer exists" }
            if (chosenChat) require(reportChatId in current.talkChatIds &&
                current.sideChats.none { it.chatId == reportChatId && it.archived }) {
                "chat_id must be this Orbit's main chat or a side chat that is not archived; check orbit_chat list"
            }
            if (chosenChat) check(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao()
                .getChatById(reportChatId) != null) { "That chat no longer exists; pick another from orbit_chat list" }
            // The WeChat channel is only for talking in WeChat; a task is never sent there on purpose.
            if (chosenChat) check(reportChatId !in OrbitWeixin.channelChats(context, orbit.id)) { WEIXIN_TARGET }
            if (dao.task(id) != null) return@serialized false
            // Inside the gate, so two calls at once cannot both find the book free.
            if (kind == OrbitWatchSources.KIND && OrbitReadingWatch.isReading(source)) {
                OrbitReadingWatch.requireOnlyWatch(dao, orbit.id, source, except = id)
            }
            if (task.state == "ACTIVE" && !OrbitRoutines.isRoutine(task)) checkRunningRoom(orbit.id)
            if (goalId.isNotBlank()) check(dao.goal(goalId)?.let { it.orbitId == orbit.id && it.state == "ACTIVE" } == true) {
                "goal_id $goalId is not an active goal of this Orbit; check orbit_goal list"
            }
            if (scheduleMode == "EVENT") {
                check(triggerTaskId != id && dao.task(triggerTaskId)?.orbitId == orbit.id) { "Choose another task in this Orbit" }
                // New task IDs cannot already be part of a cycle; trigger changes are not exposed.
            } else require(triggerTaskId.isBlank()) { "trigger_task_id only works with schedule_mode EVENT" }
            if (sourceArtifactVersionId.isNotBlank()) check(dao.artifact(sourceArtifactVersionId)?.orbitId == orbit.id) {
                "No artifact version $sourceArtifactVersionId in this Orbit; check orbit_artifact list"
            }
            dao.insertSubscribedTask(task, now)
            true
        }
        if (inserted) onTaskSaved(id, task.title)
        OrbitTaskScheduler.reschedule(context)
        return checkNotNull(dao.task(id))
    }

    suspend fun changeState(orbitId: String, taskId: String, state: String): Boolean {
        require(state in setOf("ACTIVE", "PAUSED", "CANCELLED")) { "state must be ACTIVE, PAUSED or CANCELLED" }
        val task = dao.task(taskId)?.takeIf { it.orbitId == orbitId } ?: error("No task $taskId in this Orbit; check orbit_task list")
        // The Feed and Ideas tabs live on their routines: they pause, they are never cancelled.
        check(state != "CANCELLED" || !OrbitRoutines.isProtected(task)) {
            "This routine can only be paused, not cancelled"
        }
        check(task.state != "CANCELLED" || state == "CANCELLED") { "A cancelled task cannot be resumed" }
        check(state != "ACTIVE" || task.state != "WAITING_USER") {
            "Open task details and complete the user request before continuing"
        }
        check(state != "PAUSED" || task.state != "WAITING_USER") {
            "This task is already waiting for the user; leave it waiting or cancel it"
        }
        if (task.state == state) return true
        val now = System.currentTimeMillis()
        val targetState = if (task.kind == "DAILY" && state == "CANCELLED") "PAUSED" else state
        // Read before the shared gate (a file being imported can hold its lock); edited by hand since
        // it was pinned, the script would be refused at its first run, so the task is not resumed.
        if (state == "ACTIVE") check(OrbitHookChecks.intact(context, task)) {
            context.getString(com.ai.assistance.operit.R.string.orbit_watch_script_changed,
                OrbitWatchSources.hook(task.source)?.path?.substringAfterLast('/').orEmpty())
        }
        val changed = OrbitExecutionGate.serialized {
            // Another change got there first (two resumes at once, or a run that just ended): report it as
            // not applied, so the caller reads the task again instead of seeing a stale reason.
            val latest = dao.task(taskId)
            if (latest == null || latest.version != task.version || latest.state != task.state) return@serialized false
            if (state == "ACTIVE") check(OrbitHookChecks.passed(context, task)) {
                context.getString(com.ai.assistance.operit.R.string.orbit_hook_needs_dry_run)
            }
            if (state == "ACTIVE" && task.goalId.isNotEmpty()) check(dao.goalState(task.goalId) == "ACTIVE") {
                "Resume the goal before continuing this task"
            }
            if (state == "ACTIVE") check(dao.unresolvedActions(taskId).isEmpty()) {
                "Verify the unfinished operation in task details before resuming"
            }
            // A finished reading watch left its book free; another may have taken it since.
            if (state == "ACTIVE" && task.state == "DONE" && task.kind == OrbitWatchSources.KIND &&
                OrbitReadingWatch.isReading(task.source)) {
                OrbitReadingWatch.requireOnlyWatch(dao, orbitId, task.source, except = task.id)
            }
            // Only a paused or finished task adds to the running ones; the others already count.
            // Orbit's own routines (Feed, Ideas, reviews) are never held back by the limit.
            if (state == "ACTIVE" && task.state in setOf("PAUSED", "DONE") && !OrbitRoutines.isRoutine(task)) {
                checkRunningRoom(orbitId)
            }
            val resumeAt = if (task.kind == OrbitGeofence.KIND ||
                (task.scheduleMode in timedModes && task.kind != "DAILY")) nextAt(task, now) else now
            dao.replaceDefinition(task.copy(state = targetState, nextRunAt = if (state == "ACTIVE") resumeAt else nextAt(task, now),
                updatedAt = now), task.version, task.state)
        }
        if (changed) {
            onTaskSaved(task.id, task.title)
            OrbitBrowserControl.release(task.id)
            if (task.kind == "DAILY") OrbitPreferences.getInstance(context).setProactiveEnabled(targetState == "ACTIVE", orbitId)
            OrbitTaskRunner.cancelTask(task.id)
            OrbitTaskScheduler.reschedule(context)
        }
        return changed
    }

    /** Call inside [OrbitExecutionGate.serialized], so two tasks cannot both take the last slot. */
    private suspend fun checkRunningRoom(orbitId: String) {
        val running = dao.runningTaskCount(orbitId)
        check(running < MAX_RUNNING_TASKS) {
            "$running tasks are under way (running, waiting for the user or to be verified) and at most " +
                "$MAX_RUNNING_TASKS may be; paused ones do not count. Pause or cancel ${running - MAX_RUNNING_TASKS + 1} " +
                "first (ask the user which), then try again"
        }
    }

    /**
     * Throws unless [task] may move to [chatId]: the Orbit's main chat or a side chat that is not
     * archived, for a task that is not cancelled and is not one of Orbit's own routines.
     */
    suspend fun checkChatTarget(task: OrbitTaskEntity, chatId: String) {
        check(task.state != "CANCELLED") { "A cancelled task cannot be moved; create a new one" }
        check(!OrbitRoutines.isRoutine(task)) { "Orbit's own routines stay in their own chat" }
        if (task.chatId == chatId) return
        val orbit = OrbitPreferences.getInstance(context).current().orbits.firstOrNull { it.id == task.orbitId && !it.deleting }
        checkNotNull(orbit) { "This Orbit no longer exists" }
        require(chatId in orbit.talkChatIds && orbit.sideChats.none { it.chatId == chatId && it.archived }) {
            "chat_id must be this Orbit's main chat or a side chat that is not archived; check orbit_chat list"
        }
        // Chat history settings can delete a side chat's history while the Orbit still lists it.
        check(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao().getChatById(chatId) != null) {
            "That chat no longer exists; pick another from orbit_chat list"
        }
        check(chatId !in OrbitWeixin.channelChats(context, task.orbitId)) { WEIXIN_TARGET }
    }

    /**
     * Moves a task to another of its Orbit's chats. Messages and results it sends from now on go
     * there; a turn Orbit already started in the old chat finishes there. False when the task
     * changed meanwhile and nothing was moved.
     */
    suspend fun changeChat(orbitId: String, taskId: String, chatId: String): Boolean {
        val task = dao.task(taskId)?.takeIf { it.orbitId == orbitId } ?: error("No task $taskId in this Orbit; check orbit_task list")
        if (task.chatId == chatId) return true
        val moved = OrbitExecutionGate.serialized {
            // Checked inside the gate, so a side chat being deleted cannot take the task after its sweep.
            checkChatTarget(task, chatId)
            dao.updateChat(task.id, task.version, task.state, chatId, System.currentTimeMillis())
        }
        // Results that were waiting out a busy old chat can go to the new one now.
        if (moved) {
            onTaskSaved(task.id, task.title)
            OrbitTaskScheduler.reschedule(context, syncPlaces = false)
        }
        // Concurrent moves do not bump the version. An identical move already applied is a no-op.
        return moved || dao.task(task.id)?.let {
            it.version == task.version && it.state == task.state && it.chatId == chatId
        } == true
    }

    suspend fun edit(task: OrbitTaskEntity, title: String, instruction: String, source: String,
        intervalMinutes: Int, notifyPolicy: String, runAt: Long? = null, dailyMinute: Int = task.dailyMinute,
        calendarRule: String = task.calendarRule, timeoutMinutes: Int = task.timeoutMinutes,
        useSubagent: Boolean = task.useSubagent, scheduleMode: String = task.scheduleMode,
        modelRole: String = task.modelRole): Boolean {
        OrbitModels.checkedRole(modelRole)
        check(task.state != "CANCELLED") { "A cancelled task cannot be edited; create a new one" }
        check(task.kind in setOf("URL_CHANGE", "ASSIST", OrbitWatchSources.KIND, OrbitGeofence.KIND)) { "This kind of task (${task.kind}) cannot be edited" }
        checkLocationSchedule(task.kind, scheduleMode, runAt)
        check(task.state !in setOf("WAITING_USER", "VERIFY")) {
            "Complete or cancel the pending user request before editing this task"
        }
        if (scheduleMode != task.scheduleMode && task.kind != OrbitGeofence.KIND) {
            // Only a repeating task changes how it repeats; one-off and chained tasks keep theirs.
            val repeating = setOf("INTERVAL", "DAILY") + OrbitCalendarSchedule.modes
            require(task.scheduleMode in repeating && scheduleMode in repeating) {
                "schedule_mode can only change between INTERVAL, DAILY, WEEKLY, MONTHLY and YEARLY"
            }
        }
        val protected = OrbitRoutines.isProtected(task)
        if (protected) {
            // Only when it runs can change; what it does stays as Orbit made it.
            require(title == task.title && instruction == task.instruction && source == task.source &&
                useSubagent == task.useSubagent && notifyPolicy == task.notifyPolicy &&
                timeoutMinutes == task.timeoutMinutes) {
                "Only the schedule and model of this routine can change (schedule_mode, interval_minutes, daily_time, repeat_on, model)"
            }
        }
        checkTaskFields(title, instruction, intervalMinutes, notifyPolicy, dailyMinute)
        checkTimeout(timeoutMinutes)
        require(runAt == null || scheduleMode == "ONCE") { "run_at only works with schedule_mode ONCE" }
        // Only the calendar modes keep a day rule.
        val rule = checkedRule(scheduleMode, if (scheduleMode in OrbitCalendarSchedule.modes) calendarRule else "")
        checkSource(task.kind, source)
        if (task.kind == OrbitWatchSources.KIND && OrbitReadingWatch.isReading(source)) {
            require(scheduleMode != "EVENT" || source == task.source) {
                "A reading watch checks on its own; it cannot wait on another task"
            }
            // Asks Legado, so before the shared gate; only a new book is looked up.
            if (!OrbitReadingWatch.sameBook(task.source, source)) OrbitReadingWatch.requireOnShelf(context, task.orbitId, source)
        }
        val now = System.currentTimeMillis()
        // Only a change to when it runs (or to the page it watches) sets a new next run; a new title or
        // notify policy keeps the time. Any saved edit still fences out a run in progress (replaceDefinition).
        val timingChanged = scheduleMode != task.scheduleMode || intervalMinutes != task.intervalMinutes ||
            dailyMinute != task.dailyMinute || rule != task.calendarRule || (runAt != null && runAt != task.nextRunAt)
        // Nothing to save: leave the task, its run and its pending results as they are.
        if (!timingChanged && title == task.title && instruction == task.instruction && source == task.source &&
            notifyPolicy == task.notifyPolicy && timeoutMinutes == task.timeoutMinutes && useSubagent == task.useSubagent &&
            modelRole == task.modelRole) return true
        // Only its name, how it reports, its model or its time limit: the run in progress keeps
        // going and settles as usual, so a one-off task is never run twice for a new title.
        if (!timingChanged && scheduleMode == task.scheduleMode && instruction == task.instruction &&
            source == task.source && useSubagent == task.useSubagent) {
            val saved = OrbitExecutionGate.serialized {
                dao.updateLabels(task.id, task.version, task.state, title, notifyPolicy, modelRole, timeoutMinutes, now) == 1
            }
            if (saved) onTaskSaved(task.id, title)
            return saved || dao.task(task.id)?.let {
                it.version == task.version && it.state == task.state && it.title == title &&
                    it.notifyPolicy == notifyPolicy && it.modelRole == modelRole && it.timeoutMinutes == timeoutMinutes
            } == true
        }
        val nextRun = if (task.kind == OrbitGeofence.KIND) 0L else if (!timingChanged && source == task.source) task.nextRunAt else when (scheduleMode) {
            "ONCE" -> maxOf(runAt ?: task.nextRunAt, now)
            "DAILY" -> now + OrbitCompanion.delayUntilNextCheckIn(now, dailyMinute)
            in OrbitCalendarSchedule.modes -> OrbitCalendarSchedule.next(scheduleMode, rule, dailyMinute, now)
            // A routine that runs more often starts on its new rhythm instead of running at once.
            "INTERVAL" -> if (protected) minOf(maxOf(task.nextRunAt, now), now + intervalMinutes * 60_000L) else now
            else -> now
        }
        // A notification watch given other apps or words goes on from where it reached.
        val keepBaseline = source == task.source || task.kind == OrbitWatchSources.KIND &&
            OrbitNotificationWatch.isNotifications(source) && OrbitNotificationWatch.isNotifications(task.source)
        val changed = OrbitExecutionGate.serialized {
            // Only a new book is checked: a new number of chapters keeps the book it had.
            if (task.kind == OrbitWatchSources.KIND && OrbitReadingWatch.isReading(source) &&
                !OrbitReadingWatch.sameBook(task.source, source)) {
                OrbitReadingWatch.requireOnlyWatch(dao, task.orbitId, source, except = task.id)
            }
            dao.replaceDefinition(task.copy(title = title, instruction = instruction, source = source,
                state = if (task.kind == OrbitWatchSources.KIND && OrbitWatchSources.isScript(source) &&
                    source != task.source) "PAUSED" else task.state,
                intervalMinutes = intervalMinutes, notifyPolicy = notifyPolicy, nextRunAt = nextRun,
                dailyMinute = dailyMinute, calendarRule = rule, timeoutMinutes = timeoutMinutes,
                useSubagent = useSubagent, scheduleMode = scheduleMode, modelRole = modelRole,
                lastFingerprint = if (keepBaseline) task.lastFingerprint else "",
                lastObservation = if (source == task.source) task.lastObservation else "",
                updatedAt = now), task.version, expectedState = task.state, keepBaseline = keepBaseline)
        }
        if (changed) {
            onTaskSaved(task.id, title)
            // The run in progress was fenced out: its turn already in the chat stops too, so the old
            // version cannot go on using tools while the new one runs.
            OrbitTaskRunner.cancelTask(task.id)
            OrbitTaskScheduler.reschedule(context)
        }
        return changed
    }

    /** Try the pinned script without creating an event, a run, or a chat wake. */
    suspend fun dryRun(task: OrbitTaskEntity): OrbitWatchSources.ScriptResult {
        require(OrbitHookChecks.needed(task)) { "dry_run is only for WATCH scripts; other watch sources do not need it" }
        check(task.state == "PAUSED") { "Pause this hook before dry_run" }
        OrbitExecutionGate.serialized {
            check(dao.task(task.id)?.let { it.version == task.version && it.state == "PAUSED" } == true) {
                "The task changed; read detail and retry"
            }
            OrbitHookChecks.forget(context, task.id)
        }
        val result = OrbitWatchSources.readScript(context, task.orbitId, task.source, dryRun = true,
            taskId = task.id, title = task.title)
        OrbitExecutionGate.serialized {
            check(dao.task(task.id)?.let { it.version == task.version && it.state == "PAUSED" } == true) {
                "The task changed during dry_run; read detail and retry"
            }
            OrbitHookChecks.remember(context, task)
            // It ran with these keys, so they were allowed for this script: keep that even if
            // "always allow" is turned off later.
            if (OrbitWatchSources.hook(task.source)?.env?.isNotEmpty() == true) OrbitHookVault.approve(context, task.id, task.source)
        }
        return result
    }

    suspend fun resolveAction(orbitId: String, taskId: String, actionId: String, completed: Boolean) {
        check(dao.task(taskId)?.orbitId == orbitId)
        OrbitExecutionGate.serialized {
            val receipt = checkNotNull(dao.action(actionId))
            check(receipt.taskId == taskId)
            if (completed && receipt.toolName == OrbitTaskActionTools.WRITE) {
                OrbitArtifactRepository(context).verifySavedFile(orbitId, receipt)
            } else check(dao.resolveAction(taskId, actionId, completed, System.currentTimeMillis()))
        }
    }

    /**
     * The daily check-in is no longer a built-in task. An Orbit that still has one from an older
     * version, or a manual check-in still queued, gets it cancelled; the user's own tasks are untouched.
     */
    suspend fun retireDaily() {
        for (orbit in OrbitPreferences.getInstance(context).current().orbits) {
            val retired = OrbitExecutionGate.serialized {
                val now = System.currentTimeMillis()
                dao.tasks(orbit.id).filter { isRetiredCheckIn(it) && it.state != "CANCELLED" }
                    .filter { dao.replaceDefinition(it.copy(state = "CANCELLED", updatedAt = now), it.version) }
            }
            retired.forEach {
                OrbitBrowserControl.release(it.id)
                OrbitTaskRunner.cancelTask(it.id)
            }
        }
    }

    companion object {
        /**
         * Tasks under way at once per Orbit: running, waiting for the user or for a check. Paused ones
         * are free, and Orbit's own routines count but are never refused.
         */
        const val MAX_RUNNING_TASKS = 100
        private val calendarZoneLock = Mutex()
        private const val WEIXIN_TARGET =
            "That chat is the WeChat channel; a task cannot report there. Pick the main chat or another side chat from orbit_chat list"

        /** The retired built-in daily check-in, or a manual run of it. */
        fun isRetiredCheckIn(task: OrbitTaskEntity): Boolean =
            (task.kind == "DAILY" && task.id == "daily-${task.orbitId}") ||
                (task.kind == "ONCE" && task.id.startsWith("manual-${task.orbitId}-"))

        /** A background run without its own limit gets an hour: some models are slow. */
        const val DEFAULT_TIMEOUT_MINUTES = 60

        /**
         * Runs longer than this get a lane of their own in [OrbitTaskHost], so a run of hours never
         * holds back a reminder.
         */
        const val LONG_RUN_MINUTES = 8

        /** How many long runs go side by side; a quick check never waits for a routine of an hour. */
        const val LONG_LANES = 3

        /** The ceiling matches Muse's 24 hours. */
        const val MAX_TIMEOUT_MINUTES = 24 * 60

        /** 0 keeps the default; otherwise 1 to [MAX_TIMEOUT_MINUTES]. */
        fun checkTimeout(minutes: Int) = require(minutes in 0..MAX_TIMEOUT_MINUTES) {
            "timeout_minutes must be 1 to $MAX_TIMEOUT_MINUTES (24 hours)"
        }

        fun checkTaskFields(title: String, instruction: String, intervalMinutes: Int, notifyPolicy: String, dailyMinute: Int) {
            require(title.isNotBlank()) { "title is required" }
            require(title.length <= 80) { "title has ${title.length} characters; at most 80" }
            require(instruction.isNotBlank()) { "instruction is required: say what the task should do each run" }
            require(instruction.length <= 4000) { "instruction has ${instruction.length} characters; at most 4000" }
            require(intervalMinutes in 15..10080) { "interval_minutes must be 15 to 10080 (one week), got $intervalMinutes" }
            require(notifyPolicy in setOf("CHANGES", "ALWAYS", "DIGEST")) { "notify_policy must be CHANGES, ALWAYS or DIGEST" }
            require(dailyMinute in 0 until 24 * 60) { "daily_time must be a time of day between 00:00 and 23:59" }
        }

        /** Built-in routines' limits live in the app, like their steps, so older stored copies get them too. */
        fun timeoutMinutes(task: OrbitTaskEntity): Int = when {
            task.kind == "ASSIST" && task.source == OrbitRoutines.ALIGNMENT_SOURCE -> OrbitRoutines.REVIEW_TIMEOUT_MINUTES
            task.kind == "ASSIST" && OrbitRoutines.isRoutineSource(task.source) -> OrbitRoutines.ROUTINE_TIMEOUT_MINUTES
            else -> task.timeoutMinutes.takeIf { it in 1..MAX_TIMEOUT_MINUTES } ?: DEFAULT_TIMEOUT_MINUTES
        }

        /** Only a subagent run can be long; a task handled by Orbit in the chat just wakes it. */
        fun isLongRun(task: OrbitTaskEntity): Boolean =
            task.useSubagent && timeoutMinutes(task) > LONG_RUN_MINUTES

        /** Page and script watches mostly just read and stop; the last long lane is kept for them. */
        fun isQuickCheck(task: OrbitTaskEntity): Boolean = task.kind == "URL_CHANGE" ||
            (task.kind == OrbitWatchSources.KIND && OrbitWatchSources.isScript(task.source))

        /**
         * Lane 0 runs short tasks, lanes 1 to [LONG_LANES] long ones; the last of those only watches,
         * so hour-long routines filling the others never hold a page or script check back.
         */
        fun laneTakes(lane: Int, task: OrbitTaskEntity): Boolean = when {
            lane == 0 -> !isLongRun(task)
            lane < LONG_LANES -> isLongRun(task)
            else -> isLongRun(task) && isQuickCheck(task)
        }

        /** Modes that run at a chosen time of day or moment, so resuming waits for the next one. */
        private val timedModes = setOf("ONCE", "DAILY") + OrbitCalendarSchedule.modes

        /** The stored day rule: required and normalized for calendar modes, empty for the rest. */
        fun checkedRule(scheduleMode: String, rule: String): String =
            if (scheduleMode in OrbitCalendarSchedule.modes) {
                require(rule.isNotBlank()) { "$scheduleMode needs repeat_on" }
                OrbitCalendarSchedule.normalize(scheduleMode, rule)
            } else {
                require(rule.isBlank()) { "repeat_on only works with WEEKLY, MONTHLY or YEARLY" }
                ""
            }

        /** A WATCH task names what it watches; other tasks may name a web page. */
        fun checkSource(kind: String, source: String) {
            if (kind == OrbitGeofence.KIND) OrbitGeofenceDefinition.parse(source)
            else if (kind == OrbitWatchSources.KIND) OrbitWatchSources.validate(source)
            else if (kind == "ASSIST" && OrbitRoutines.isRoutineSource(source)) return
            else if (kind == "URL_CHANGE" || source.isNotBlank()) validateSource(source)
        }

        /** Tasks whose source is read without the model; an unchanged source can skip the model. */
        fun prechecked(task: OrbitTaskEntity) = task.kind == "URL_CHANGE" || task.kind == OrbitWatchSources.KIND ||
            (task.kind == "ASSIST" && task.source == OrbitRoutines.CHAT_SOURCE)

        fun validateSource(source: String) {
            require(source.length <= 2048)
            val uri = URI(source)
            require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.fragment == null) { "Use an http(s) URL without credentials or a fragment" }
        }

        private fun checkLocationSchedule(kind: String, mode: String, runAt: Long?) {
            if (kind == OrbitGeofence.KIND) require(mode in setOf("ONCE", "INTERVAL") && runAt == null) {
                "GEOFENCE uses ONCE (one arrival/departure) or INTERVAL (every arrival/departure), without run_at"
            }
        }

        /** [startedAt] is when the run that just ended began; it tells a run on time from one started early by hand. */
        fun nextAt(task: OrbitTaskEntity, now: Long, startedAt: Long = now): Long =
            if (task.kind == OrbitGeofence.KIND) 0L
            else if (task.kind == "DAILY" || task.scheduleMode == "DAILY") now + OrbitCompanion.delayUntilNextCheckIn(now, task.dailyMinute)
            else if (task.scheduleMode in OrbitCalendarSchedule.modes)
                OrbitCalendarSchedule.next(task.scheduleMode, task.calendarRule, task.dailyMinute, now)
            else if (task.scheduleMode == "ONCE") maxOf(task.nextRunAt, now)
            else if (task.scheduleMode == "INTERVAL")
                intervalNext(task.nextRunAt, task.intervalMinutes.coerceAtLeast(15) * 60_000L, now, startedAt)
            else now + task.intervalMinutes.coerceAtLeast(15) * 60_000L

        /**
         * An interval task keeps its beat: after a run that began at or after its due time, the next
         * turn is that time plus whole intervals, so a run's own length does not push every later turn
         * back. Turns missed while it ran are skipped. A run begun before its time (by hand) starts a
         * fresh beat from [now], however long it took.
         */
        internal fun intervalNext(dueAt: Long, step: Long, now: Long, startedAt: Long = now): Long =
            if (dueAt in 1..minOf(startedAt, now)) dueAt + ((now - dueAt) / step + 1) * step else now + step
    }
}

package com.ai.assistance.operit.features.orbit

import android.content.Context
import androidx.room.withTransaction
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitGoalEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class OrbitGoalRepository(private val context: Context) {
    private val db = AppDatabase.getDatabase(context)
    val dao = db.orbitTaskDao()
    suspend fun create(orbitId: String, title: String, plan: String, requestId: String): OrbitGoalEntity {
        checkGoalText(title, plan)
        check(OrbitPreferences.getInstance(context).current().orbits.any { it.id == orbitId && !it.deleting }) { "This Orbit no longer exists" }
        val id = UUID.nameUUIDFromBytes("$orbitId:goal:$requestId".toByteArray()).toString()
        val now = System.currentTimeMillis()
        OrbitExecutionGate.serialized {
            check(dao.goals(orbitId).count { it.state != "CANCELLED" } < 50 || dao.goal(id) != null) {
                "There are already 50 open goals; finish or cancel some before adding another"
            }
            dao.insertGoal(OrbitGoalEntity(id, orbitId, title.trim(), plan.trim(), "ACTIVE", 1, now, now))
        }
        // The first goal starts the morning briefing; it skips itself while no goal is active.
        OrbitPreferences.getInstance(context).current().orbits.firstOrNull { it.id == orbitId }
            ?.let { OrbitRoutines.ensureGoalBriefing(context, it) }
        return checkNotNull(dao.goal(id))
    }
    /** [changed]: whether this call changed the rule; [taskRules]: that task's rules right after it, as JSON. */
    data class Delegation(val changed: Boolean, val taskRules: String)

    /** Grants ([condition] set) or revokes one action for one task. */
    suspend fun delegate(goalId: String, taskId: String, action: String, condition: String?): Delegation =
        OrbitExecutionGate.serialized {
            // Read inside the gate: a grant from another chat may have landed since the caller looked.
            val goal = checkNotNull(dao.goal(goalId)) { "Goal $goalId no longer exists" }
            if (condition != null) {
                check(goal.state != "CANCELLED") { "Goal is cancelled" }
                val task = dao.task(taskId)?.takeIf { it.orbitId == goal.orbitId }
                    ?: error("Choose a task from this Orbit: orbit_task action=list shows every task, orbit_goal detail shows the goal's steps")
                check(task.state != "CANCELLED") { "Task $taskId is cancelled" }
                // A task without its own background run wakes Orbit in the chat, where only the user's own
                // messages may change goals, so a rule for it could never be used.
                check(task.useSubagent) {
                    "Task $taskId wakes you in the chat instead of running on its own; only a background task " +
                        "(orbit_task use_subagent=true) can use a delegation"
                }
            }
            // Rules of tasks that are gone or cancelled for good can never be used again.
            val live = dao.liveTaskIds(goal.orbitId).toHashSet()
            val rules = OrbitGoalDelegation.rulesAfter(goal, taskId, action, condition, live)
            fun taskRules(raw: String) = org.json.JSONObject(raw).optJSONObject(taskId) ?: org.json.JSONObject()
            if (rules != goal.backgroundRules) check(dao.saveGoal(goal.copy(backgroundRules = rules, updatedAt = System.currentTimeMillis()), goal.version)) {
                "The goal changed meanwhile; read it again and retry"
            }
            Delegation(taskRules(rules).optString(action) != taskRules(goal.backgroundRules).optString(action), taskRules(rules).toString())
        }

    data class BackgroundChange(val chatId: String, val action: String, val condition: String, val reason: String, val resumeWhen: String)

    suspend fun update(goal: OrbitGoalEntity, title: String, plan: String, state: String, background: BackgroundChange? = null) {
        checkGoalText(title, plan)
        require(state in setOf("ACTIVE", "PAUSED", "CANCELLED")) { "state must be ACTIVE, PAUSED or CANCELLED" }
        check(goal.state != "CANCELLED" || state == "CANCELLED") { "A cancelled goal cannot be changed; create a new goal instead" }
        OrbitExecutionGate.serialized {
            // One transaction: a run that times out or is taken over cannot slip in between the lease
            // check and the write.
            db.withTransaction {
                val history = if (background == null) goal.backgroundHistory else {
                    val scope = checkNotNull(OrbitTaskExecution.resolve(context, background.chatId)) { "This change requires a running task" }
                    check(scope.binding.rootChatId == background.chatId && scope.task.orbitId == goal.orbitId) { "Only the delegated task root can change this goal" }
                    check(goal.state != "CANCELLED") { "Goal is cancelled" }
                    val record = OrbitGoalDelegation.recordedChange(goal, scope.task.id, background.action, background.condition, background.reason, background.resumeWhen)
                    if (title.trim() == goal.title && plan.trim() == goal.plan && state == goal.state) goal.backgroundHistory else record
                }
                check(dao.saveGoal(goal.copy(backgroundHistory = history, title = title.trim(), plan = plan.trim(), state = state,
                    updatedAt = System.currentTimeMillis()), goal.version)) { "The goal changed meanwhile; read it again and retry" }
            }
            if (state != goal.state && state != "ACTIVE") {
                // The delegated task may be one of the jobs stopped by its own goal change.
                withContext(NonCancellable) {
                    dao.goalTaskIds(goal.orbitId, goal.id).forEach {
                        OrbitTaskRunner.cancelTask(it)
                        OrbitBrowserControl.release(it)
                    }
                }
            }
        }
        withContext(NonCancellable) { OrbitTaskScheduler.reschedule(context) }
    }

    private fun checkGoalText(title: String, plan: String) {
        require(title.isNotBlank()) { "title is required" }
        require(title.length <= 80) { "title has ${title.length} characters; at most 80" }
        require(plan.length <= 8000) { "plan has ${plan.length} characters; at most 8000" }
    }
}

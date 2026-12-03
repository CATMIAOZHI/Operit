package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitGoalEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class OrbitGoalRepository(private val context: Context) {
    val dao = AppDatabase.getDatabase(context).orbitTaskDao()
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
    suspend fun delegate(goal: OrbitGoalEntity, taskId: String, action: String, condition: String?) {
        OrbitExecutionGate.serialized {
            if (condition != null) {
                check(goal.state != "CANCELLED") { "Goal is cancelled" }
                check(dao.task(taskId)?.orbitId == goal.orbitId) { "Choose a task from this Orbit" }
            }
            val rules = OrbitGoalDelegation.rulesAfter(goal, taskId, action, condition)
            check(dao.saveGoal(goal.copy(backgroundRules = rules, updatedAt = System.currentTimeMillis()), goal.version)) {
                "The goal changed meanwhile; read it again and retry"
            }
        }
    }

    data class BackgroundChange(val chatId: String, val action: String, val condition: String, val reason: String, val resumeWhen: String)

    suspend fun update(goal: OrbitGoalEntity, title: String, plan: String, state: String, background: BackgroundChange? = null) {
        checkGoalText(title, plan)
        require(state in setOf("ACTIVE", "PAUSED", "CANCELLED")) { "state must be ACTIVE, PAUSED or CANCELLED" }
        check(goal.state != "CANCELLED" || state == "CANCELLED") { "A cancelled goal cannot be changed; create a new goal instead" }
        OrbitExecutionGate.serialized {
            val history = if (background == null) goal.backgroundHistory else {
                val scope = checkNotNull(OrbitTaskExecution.resolve(context, background.chatId)) { "This change requires a running task" }
                check(scope.binding.rootChatId == background.chatId && scope.task.orbitId == goal.orbitId) { "Only the delegated task root can change this goal" }
                check(goal.state != "CANCELLED") { "Goal is cancelled" }
                val record = OrbitGoalDelegation.recordedChange(goal, scope.task.id, background.action, background.condition, background.reason, background.resumeWhen)
                if (title.trim() == goal.title && plan.trim() == goal.plan && state == goal.state) goal.backgroundHistory else record
            }
            check(dao.saveGoal(goal.copy(backgroundHistory = history, title = title.trim(), plan = plan.trim(), state = state,
                updatedAt = System.currentTimeMillis()), goal.version)) { "The goal changed meanwhile; read it again and retry" }
            if (state != goal.state && state != "ACTIVE") {
                // The delegated task may be one of the jobs stopped by its own goal change.
                withContext(NonCancellable) {
                    dao.tasks(goal.orbitId).filter { it.goalId == goal.id }.forEach {
                        OrbitTaskRunner.cancelTask(it.id)
                        OrbitBrowserControl.release(it.id)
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

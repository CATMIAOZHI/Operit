package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.OrbitGoalEntity
import org.json.JSONArray
import org.json.JSONObject

/** A rule belongs to one goal, one host-assigned task and one action. */
internal object OrbitGoalDelegation {
    val actions = setOf("update", "pause", "resume", "cancel")

    /** [liveTaskIds]: when given, rules of other tasks (deleted or cancelled for good) are dropped. */
    fun rulesAfter(goal: OrbitGoalEntity, taskId: String, action: String, condition: String?, liveTaskIds: Set<String>? = null): String {
        require(action in actions) { "delegated_action must be update, pause, resume or cancel" }
        val rules = JSONObject(goal.backgroundRules)
        if (liveTaskIds != null) rules.keys().asSequence().toList().filter { it !in liveTaskIds }.forEach { rules.remove(it) }
        val taskRules = rules.optJSONObject(taskId) ?: JSONObject()
        if (condition == null) taskRules.remove(action) else {
            require(condition.isNotBlank() && condition.length <= 1000) { "Provide the user's condition (1–1000 characters)" }
            taskRules.put(action, condition)
        }
        if (taskRules.length() == 0) rules.remove(taskId) else rules.put(taskId, taskRules)
        return rules.toString()
    }

    fun recordedChange(goal: OrbitGoalEntity, taskId: String, action: String, expectedCondition: String, reason: String, resumeWhen: String): String {
        val condition = JSONObject(goal.backgroundRules).optJSONObject(taskId)?.optString(action).orEmpty()
        require(action in actions && condition.isNotBlank()) {
            "This task has no $action delegation for this goal. Use orbit_goal_note log for progress or report the proposed change to the user."
        }
        require(condition == expectedCondition) { "Read detail and supply the current my_delegation condition for $action" }
        require(reason.isNotBlank() && reason.length <= 1000) { "Provide the observed facts satisfying the delegated condition (reason, 1–1000 characters)" }
        if (action == "pause") require(resumeWhen.isNotBlank() && resumeWhen.length <= 1000) {
            "Provide resume_when for a paused goal (1–1000 characters)"
        }
        val history = JSONArray(goal.backgroundHistory)
        while (history.length() >= 20) history.remove(0)
        val entry = JSONObject().put("at", System.currentTimeMillis()).put("task_id", taskId)
            .put("action", action).put("condition", condition).put("reason", reason)
        if (action == "pause") entry.put("resume_when", resumeWhen)
        return history.put(entry).toString()
    }
}

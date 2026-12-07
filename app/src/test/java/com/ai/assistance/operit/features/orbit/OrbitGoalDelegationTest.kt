package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.OrbitGoalEntity
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class OrbitGoalDelegationTest {
    private val goal = OrbitGoalEntity("goal", "orbit", "Interview", "", "ACTIVE", 1, 0, 0)
    private fun grant(action: String) = goal.copy(backgroundRules =
        OrbitGoalDelegation.rulesAfter(goal, "monitor", action, "The employer withdrew the job"))
    private fun change(g: OrbitGoalEntity, task: String, action: String, resume: String = "") =
        OrbitGoalDelegation.recordedChange(g, task, action, "The employer withdrew the job", "Checked employer notice", resume)

    @Test fun cancellationNeedsItsOwnRuleForThisTaskAndGoal() {
        val granted = grant("cancel")
        assertEquals("cancel", JSONArray(change(granted, "monitor", "cancel")).getJSONObject(0).getString("action"))
        for (other in listOf(goal, grant("update"), grant("pause"))) {
            assertThrows(IllegalArgumentException::class.java) { change(other, "monitor", "cancel") }
        }
        assertThrows(IllegalArgumentException::class.java) { change(granted, "other", "cancel") }
        val amended = granted.copy(backgroundRules = OrbitGoalDelegation.rulesAfter(granted, "monitor", "cancel", "User accepted another job"))
        assertThrows(IllegalArgumentException::class.java) { change(amended, "monitor", "cancel") }
        val revoked = granted.copy(backgroundRules = OrbitGoalDelegation.rulesAfter(granted, "monitor", "cancel", null))
        assertThrows(IllegalArgumentException::class.java) { change(revoked, "monitor", "cancel") }
    }

    @Test fun pausedGoalRecordsConditionEvidenceAndResumeCriteria() {
        val granted = grant("pause")
        assertThrows(IllegalArgumentException::class.java) { change(granted, "monitor", "pause") }
        val note = JSONArray(change(granted, "monitor", "pause", "User confirms a new date")).getJSONObject(0)
        assertEquals("The employer withdrew the job", note.getString("condition"))
        assertEquals("Checked employer notice", note.getString("reason"))
        assertEquals("User confirms a new date", note.getString("resume_when"))
    }

    @Test fun savingRulesDropsTasksThatCanNeverRunAgain() {
        val two = goal.copy(backgroundRules = OrbitGoalDelegation.rulesAfter(grant("pause"), "gone", "pause", "Anything"))
        val rules = org.json.JSONObject(OrbitGoalDelegation.rulesAfter(two, "monitor", "resume", "User is back", setOf("monitor")))
        assertFalse(rules.has("gone"))
        assertEquals(setOf("pause", "resume"), rules.getJSONObject("monitor").keys().asSequence().toSet())
    }
}

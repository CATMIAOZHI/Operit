package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.tools.defaultTool.ToolGetter
import com.ai.assistance.operit.core.tools.phone.PhoneActStreams
import com.ai.assistance.operit.core.tools.phone.PhoneActionRows
import com.ai.assistance.operit.core.tools.phone.PhoneControlBatch
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import org.json.JSONArray

/**
 * The built-in browser's act: several page actions in one call, each run as soon as the model has
 * written it (see [com.ai.assistance.operit.core.tools.phone.PhoneActTap]), with one reply at the end.
 */
internal object BrowserActTools {
    const val NAME = "browser:act"
    /** What says which page the actions are for; written before them. */
    val IDS = listOf("page_id")
    const val STOPPED = "Browser actions were stopped, so the remaining actions were not run. " +
        "An attempted action may have taken effect; read the page before acting."

    /**
     * Runs a browser:act call. [streamed] carries its actions while the model still writes them; the
     * finished call then collects that run's result instead of acting again.
     */
    suspend fun execute(context: Context, tool: AITool, streamed: PhoneActionRows? = null): ToolResult {
        val args = tool.parameters.associate { it.name to it.value }
        if (streamed == null) {
            val runtime = ToolExecutionManager.currentToolRuntimeContext()
            PhoneActStreams.claimAct(NAME, IDS, args, runtime?.timingScopeId, runtime?.callerChatId, ::actions) {
                "These actions already ran for page_id=${args["page_id"]}. Do not repeat them; read the page again."
            }?.let { return it.copy(toolName = tool.name) }
        }
        val rows = streamed ?: try {
            PhoneActionRows.of(actions(args))
        } catch (e: Exception) {
            return ToolResult(toolName = tool.name, success = false, result = StringResultData(""),
                error = e.message ?: "actions could not be read.")
        }
        return ToolGetter.getBrowserSessionTools(context).act(tool, args, rows, streamed != null)
    }

    /** The call's actions, each field as written: text, a number, true or false. */
    fun actions(args: Map<String, String>): List<Map<String, String>> {
        val array = JSONArray(requireNotNull(args["actions"]) { "actions is required." })
        require(array.length() in 1..PhoneControlBatch.MAX_ACTIONS) {
            "actions must hold 1 to ${PhoneControlBatch.MAX_ACTIONS} actions."
        }
        return (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            row.keys().asSequence().associateWith { key ->
                val value = row.get(key)
                require(value is String || value is Number || value is Boolean) {
                    "actions[$index].$key must be text, a number, true or false."
                }
                value.toString()
            }
        }
    }
}

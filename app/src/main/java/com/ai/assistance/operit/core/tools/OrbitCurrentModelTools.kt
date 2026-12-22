package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import org.json.JSONObject

/**
 * Tells Orbit, or its subagent or task, which model it is running on. It reads the model that wrote
 * the call, not the one picked in settings, so it is right after a switch and on another model's work.
 */
internal object OrbitCurrentModelTools {
    const val NAME = "orbit_current_model"

    val prompt = ToolPrompt(
        name = NAME,
        description = "Which model you are running on right now. Use it when the user asks what model you are, or before saying it; do not guess. " +
            "查询你自己现在用的是什么模型。用户问你是什么模型时先查，不要凭印象回答。只读。",
        parametersStructured = emptyList(),
        details = """
  - model is the model chosen for this turn, by its name in the configuration (null when none is set; a service may add its own suffix when it sends the request), configuration is the user's name for that model configuration, provider is the service it is called through, sees_pictures is whether it is set up to read pictures itself.
  - It is the model writing this turn. A subagent or background task may run on another one and gets its own answer. A model switched during the turn takes effect from the next turn.
  - To see all configurations or to switch models, the main chat uses orbit_models.
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        try {
            val runtime = ToolExecutionManager.currentToolRuntimeContext()
            checkNotNull(OrbitMemoryScope.owner(context, runtime?.callerChatId)) { "This is not an Orbit chat" }
            val model = checkNotNull(runtime?.callerModel) {
                "No model is running this call; it only works when called in a turn"
            }
            ToolResult(tool.name, true, StringResultData(JSONObject()
                .put("model", model.model.ifBlank { null } ?: JSONObject.NULL)
                .put("configuration", model.configName)
                .put("provider", model.provider)
                .put("sees_pictures", runtime?.parentModelSupportsVision == true)
                .toString()))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(tool.name, false, StringResultData(""), error = e.message ?: e.toString())
        }
    }
}

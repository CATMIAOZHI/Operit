package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.BuildConfig
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.updates.UpdateManager
import com.ai.assistance.operit.data.updates.UpdateStatus
import com.ai.assistance.operit.features.orbit.OrbitAppUpdate
import com.ai.assistance.operit.features.orbit.OrbitMemoryScope
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Tells Orbit which version of the app is installed and which is the newest it can update to. */
internal object OrbitVersionTools {
    const val NAME = "orbit_app_version"

    val prompt = ToolPrompt(
        name = NAME,
        description = "The installed version of the Orbit app and the newest version out now. Use it when the user asks which version this is or whether there is an update; do not guess. " +
            "查询 Orbit 应用现在装的版本和最新的版本。用户问版本、问有没有更新时先查，不要凭印象回答。只读。",
        parametersStructured = emptyList(),
        details = """
  - It looks online each time, which can take a while. current_version is the installed one. latest_version is the newest one this app can update to, the same as current_version when there is nothing newer.
  - update_available says whether latest_version is newer. release_page tells what changed; open it only when the user asks about that.
  - When the check could not be done, latest_version and update_available are null and check_error says why: whether there is an update is then unknown.
  - It does not install anything. The user updates under Settings → About.
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext { run(context, tool) }

    suspend fun run(context: Context, tool: AITool): ToolResult = try {
        checkNotNull(OrbitMemoryScope.owner(context, ToolExecutionManager.currentToolRuntimeContext()?.callerChatId)) {
            "This is not an Orbit chat"
        }
        val current = BuildConfig.VERSION_NAME
        val json = JSONObject().put("current_version", current)
        fun found(latest: Any, newer: Any, page: String) =
            json.put("latest_version", latest).put("update_available", newer).put("release_page", page)
        when (val status = UpdateManager.getInstance(context).checkForUpdates(current)) {
            is UpdateStatus.Available -> found(status.newVersion, true, status.updateUrl)
            is UpdateStatus.PatchAvailable -> found(status.newVersion, true, status.updateUrl)
            is UpdateStatus.UpToDate -> found(current, false, OrbitAppUpdate.releasesUrl())
            else -> found(JSONObject.NULL, JSONObject.NULL, OrbitAppUpdate.releasesUrl())
                .put("check_error", (status as? UpdateStatus.Error)?.message ?: "The check did not finish")
        }
        ToolResult(tool.name, true, StringResultData(json.toString()))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ToolResult(tool.name, false, StringResultData(""), error = e.message ?: e.toString())
    }
}

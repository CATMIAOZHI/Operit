package com.ai.assistance.operit.core.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.config.SystemToolPrompts
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.features.orbit.OrbitPromptDefaults
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatTodoAvailabilityTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun disabledCallsReturnTheReasonBeforeReviewOrExecution() = runBlocking {
        assumeFalse(ChatTodoTool.ENABLED)
        val handler = AIToolHandler.getInstance(context)
        val expected = context.getString(R.string.chat_todo_tool_disabled)
        for (tool in listOf(AITool("todowrite"), AITool("package_proxy", listOf(ToolParameter("tool_name", "todowrite"))))) {
            val direct = handler.executeTool(tool)
            assertFalse(direct.success)
            assertEquals(expected, direct.error)
            val chat = ToolExecutionManager.buildCallDeniedResult(context, ToolInvocation(tool, "", 0..0), null)
            assertEquals(false, chat?.success)
            assertEquals(expected, chat?.error)
        }
    }

    @Test fun orbitHandbooksAndInheritedInstructionsFollowTheSwitch() {
        for (english in listOf(true, false)) {
            val handbook = OrbitPromptDefaults.prompt(context, english)
            assertEquals(ChatTodoTool.ENABLED, "`todowrite`" in handbook)
            assertFalse("{{chat_todo_guidance}}" in handbook)
            val language = if (english) "en" else "zh"
            val oldInstruction = context.assets.open("orbit_prompt/$language/chat_todo.md").bufferedReader().use { it.readText().trim() }
            val saved = "First instruction\n$oldInstruction\nLast instruction"
            val clean = SystemToolPrompts.withoutDisabledTodoInstructions(context, saved)
            assertEquals(ChatTodoTool.ENABLED, "todowrite" in clean)
            assertTrue(clean.startsWith("First instruction\n") && clean.endsWith("\nLast instruction"))
        }
    }
}

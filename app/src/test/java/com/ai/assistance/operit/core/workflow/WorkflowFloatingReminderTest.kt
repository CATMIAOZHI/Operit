package com.ai.assistance.operit.core.workflow

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardChatManagerTool
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ExecuteNode
import com.ai.assistance.operit.data.model.ParameterValue.StaticValue
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.TriggerNode
import com.ai.assistance.operit.data.model.Workflow
import com.ai.assistance.operit.data.model.WorkflowNodeConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowFloatingReminderTest {
    @Test fun savedBallReminderStillDispatchesItsMessageAndCleanup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val handler = mock<AIToolHandler>()
        val calls = mutableListOf<AITool>()
        whenever(handler.executeTool(any())).thenAnswer { invocation ->
            val tool = invocation.getArgument<AITool>(0)
            calls.add(tool)
            if (tool.name == "start_chat_service") {
                runBlocking { StandardChatManagerTool(context).startChatService(tool) }
            } else {
                ToolResult(tool.name, true, StringResultData("ok"))
            }
        }
        val trigger = TriggerNode(id = "trigger", triggerType = "schedule")
        val start = ExecuteNode(id = "start", actionType = "start_chat_service", actionConfig = mapOf(
            "initial_mode" to StaticValue("BALL"), "keep_if_exists" to StaticValue("true")))
        val send = ExecuteNode(id = "send", actionType = "send_message_to_ai", actionConfig = mapOf(
            "chat_id" to StaticValue("original-chat"), "message" to StaticValue("reminder")))
        val cleanup = ExecuteNode(id = "delete", actionType = "delete_workflow")
        val nodes = listOf(trigger, start, send, cleanup)
        val workflow = Workflow(id = "old-reminder", nodes = nodes, connections = nodes.zipWithNext { a, b ->
            WorkflowNodeConnection(sourceNodeId = a.id, targetNodeId = b.id, condition = "on_success")
        })
        val result = WorkflowExecutor(context, handler).executeWorkflow(workflow, trigger.id) { _, _ -> }
        assertTrue(result.message, result.success)
        assertEquals(NodeExecutionState.Success(context.getString(R.string.workflow_floating_chat_skipped)),
            result.nodeResults[start.id])
        assertEquals(listOf(start.actionType, send.actionType, cleanup.actionType), calls.map { it.name })
        assertEquals(mapOf("chat_id" to "original-chat", "message" to "reminder"),
            calls[1].parameters.associate { it.name to it.value })
    }
}

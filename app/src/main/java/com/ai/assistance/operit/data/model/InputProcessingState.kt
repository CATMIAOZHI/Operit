package com.ai.assistance.operit.data.model

/** UI状态，用于显示AI服务在做什么 */
sealed class InputProcessingState {
    /** 空闲状态 */
    object Idle : InputProcessingState()

    /** 正在处理，例如准备请求或解析响应 */
    data class Processing(val message: String) : InputProcessingState()

    /** 正在连接到AI服务 */
    data class Connecting(val message: String) : InputProcessingState()

    /** 正在从AI服务接收数据 */
    data class Receiving(val message: String, val samplingId: String? = null) : InputProcessingState()

    /** 新增：正在执行工具 */
    data class ExecutingTool(
        val toolName: String,
        val timingScopeId: String? = null,
        /** Invocation index to resolved tool name. The display string is not a wire format. */
        val invocations: Map<Int, String> = emptyMap(),
    ) : InputProcessingState()

    data class ToolProgress(
        val toolName: String,
        val progress: Float,
        val message: String = ""
    ) : InputProcessingState()

    /** 新增：正在处理工具结果 */
    data class ProcessingToolResult(val toolName: String) : InputProcessingState()

    /** 新增：正在总结记忆 */
    class ManualCompaction(val chatId: String, val stop: () -> Unit)
    data class Summarizing(val message: String, val manualCommand: ManualCompaction? = null) : InputProcessingState()

    /** 新增：正在执行计划 */
    data class ExecutingPlan(val message: String) : InputProcessingState()

    /** 处理完成 */
    object Completed : InputProcessingState()

    /**
     * 发生错误。[unreachable]：请求没到服务器或没收到回应（断网之类），Orbit 用它把消息标成未发出。
     */
    data class Error(val message: String, val unreachable: Boolean = false) : InputProcessingState()
}

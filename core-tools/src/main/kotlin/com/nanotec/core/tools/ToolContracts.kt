package com.nanotec.core.tools

data class ToolExecutionContext(
    val sessionId: String,
    val projectId: String?,
    val projectRoot: String?,
    val agentProfile: String,
    val messageId: String,
    val subagentDepth: Int
)

sealed interface ToolResult {
    val auditId: String

    data class Success(
        val dataJson: String,
        override val auditId: String = "",
        val metadata: Map<String, String> = emptyMap()
    ) : ToolResult {
        val outputJson: String get() = dataJson
    }

    data class Failure(
        val safeError: String,
        val retryable: Boolean = false,
        override val auditId: String = ""
    ) : ToolResult {
        val safeMessage: String get() = safeError
        val retryableByModel: Boolean get() = retryable
    }
}

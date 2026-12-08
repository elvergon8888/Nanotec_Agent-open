package com.nanotec.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

enum class ProviderKind { OPENAI_COMPATIBLE, ANTHROPIC, GOOGLE, LOCAL_OLLAMA }

data class ModelDescriptor(
    val provider: ProviderKind,
    val modelId: String,
    val baseUrl: String,
    val contextWindowTokens: Int,
    val defaultMaxOutputTokens: Int,
    val supportsToolCalling: Boolean,
    val supportsPromptCaching: Boolean,
    /** Id de configuración de proveedor cuyo API key debe usarse (null = clave por tipo de proveedor). */
    val apiKeyRef: String? = null
)

data class GenerationConfig(
    val maxOutputTokens: Int,
    val temperature: Double? = null,
    val stopSequences: List<String> = emptyList()
)

sealed interface ChatMessage {
    data class System(val text: String) : ChatMessage
    data class User(val text: String) : ChatMessage
    data class Assistant(
        val text: String?,
        val toolCalls: List<ModelToolCall> = emptyList()
    ) : ChatMessage
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: String,
        val isError: Boolean
    ) : ChatMessage
}

data class ModelToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JsonObject
)

data class ModelToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject,
    val providerExecuted: Boolean = false,
    val requestId: String = id
)

data class TokenUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int = 0
)

enum class FinishReason { STOP, TOOL_CALLS, LENGTH, CONTENT_FILTER, ERROR }

sealed interface ModelStreamEvent {
    data class TextDelta(val delta: String) : ModelStreamEvent
    data class ReasoningDelta(val delta: String) : ModelStreamEvent
    data class ToolCallReady(
        val call: ModelToolCall,
        val providerResultJson: String? = null
    ) : ModelStreamEvent
    data class ProviderToolResult(
        val callId: String,
        val resultJson: String?,
        val isDelta: Boolean = false
    ) : ModelStreamEvent
    data class UsageReported(val usage: TokenUsage) : ModelStreamEvent
    data class Finished(val reason: FinishReason, val usage: TokenUsage?) : ModelStreamEvent
}

data class ModelRequest(
    val model: ModelDescriptor,
    val messages: List<ChatMessage>,
    val tools: List<ModelToolDefinition> = emptyList(),
    val generation: GenerationConfig,
    val promptCacheKey: String? = null
)

data class CompactRequest(
    val model: ModelDescriptor,
    val messagesToCompact: List<ChatMessage>,
    val maxOutputTokens: Int = 4096
) {
    init {
        require(maxOutputTokens > 0) { "maxOutputTokens debe ser positivo" }
    }
}

data class CompactResult(val summaryText: String, val usage: TokenUsage?)

interface ModelClient {
    val providerKind: ProviderKind
    fun stream(request: ModelRequest): Flow<ModelStreamEvent>
    suspend fun compact(request: CompactRequest): CompactResult =
        throw UnsupportedOperationException("Compactación no soportada")
}

interface CompactCapableModelClient : ModelClient

interface ProviderRegistry {
    fun clientFor(provider: ProviderKind): ModelClient
    suspend fun resolveModel(modelId: String): ModelDescriptor
}

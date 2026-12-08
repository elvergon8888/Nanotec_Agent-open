package com.nanotec.core.agent

import com.nanotec.core.agent.hardening.ProviderExecutedRecorder
import com.nanotec.core.model.*
import com.nanotec.core.security.AuthorizationGate
import com.nanotec.core.security.SafeErrorSanitizer
import com.nanotec.core.security.UserDeclinedCancellationException
import com.nanotec.core.tools.ToolExecutionContext
import com.nanotec.core.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

fun interface ToolRuntimeExecutor {
    suspend fun runTools(
        calls: List<ModelToolCall>,
        ctx: ToolExecutionContext,
        gate: AuthorizationGate
    ): List<Pair<ModelToolCall, ToolResult>>
}

interface SessionMemoryPort {
    suspend fun getContextWindowLimit(sessionId: String): Int
    suspend fun loadActiveMessages(sessionId: String): List<ChatMessage>
    suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String
    suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String)
    suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage)
    suspend fun listPendingInputs(sessionId: String): List<String>
    suspend fun markInputDrained(sessionId: String, inputText: String)
}

sealed interface AgentLoopEvent {
    data class TextDelta(val text: String) : AgentLoopEvent
    data class ProviderToolObserved(val callId: String, val toolName: String) : AgentLoopEvent
    data class LocalToolDispatched(val callId: String, val toolName: String, val arguments: String = "{}") : AgentLoopEvent
    data class LocalToolCompleted(val callId: String, val toolName: String, val success: Boolean, val result: String? = null) : AgentLoopEvent
    data class ContextCompacted(val compactedCount: Int) : AgentLoopEvent
    data class StepCompleted(val step: Int, val finishReason: FinishReason, val usage: TokenUsage) : AgentLoopEvent
    data class Failed(val safeMessage: String) : AgentLoopEvent
}

class AgentLoop(
    private val memory: SessionMemoryPort,
    private val providerRegistry: ProviderRegistry,
    private val toolRuntime: ToolRuntimeExecutor,
    private val gate: AuthorizationGate,
    private val toolDefinitionsProvider: (Set<String>?) -> List<ModelToolDefinition>,
    private val maxSteps: Int = 20,
    /** Instrucciones de sistema; antes el modelo no recibía ninguna y no sabía que tenía herramientas. */
    private val systemPrompt: String? = null,
    /** Prompt por turno (modo plan/build, instrucciones del proyecto); tiene prioridad sobre systemPrompt. */
    private val systemPromptProvider: (suspend (agentProfile: String, projectRoot: String?) -> String?)? = null
) {
    fun runTurn(
        sessionId: String,
        projectId: String?,
        projectRoot: String?,
        agentProfile: String,
        userPrompt: String,
        modelId: String,
        allowedActions: Set<String>? = null
    ): Flow<AgentLoopEvent> = flow {
        require(maxSteps > 0) { "maxSteps debe ser positivo" }
        val model = providerRegistry.resolveModel(modelId)
        val client = providerRegistry.clientFor(model.provider)

        val turnPrompt = runCatching { systemPromptProvider?.invoke(agentProfile, projectRoot) }.getOrNull() ?: systemPrompt
        memory.appendMessage(sessionId, ChatMessage.User(userPrompt), estimateTokens(userPrompt))
        var totalUsage = TokenUsage(0, 0)
        // Uso REAL del contexto en el paso anterior (lo que el proveedor contó), para compactar bien.
        var lastContextTokens = 0
        val requestIdsByCall = mutableMapOf<String, String>()

        for (step in 1..maxSteps) {
            currentCoroutineContext().ensureActive()
            maybeCompactAt75Percent(sessionId, model, client, lastContextTokens)?.let {
                emit(AgentLoopEvent.ContextCompacted(it))
            }

            val request = ModelRequest(
                model = model,
                messages = (turnPrompt?.takeIf { it.isNotBlank() }?.let { listOf<ChatMessage>(ChatMessage.System(it)) }
                    ?: emptyList()) + memory.loadActiveMessages(sessionId),
                tools = toolDefinitionsProvider(allowedActions),
                generation = GenerationConfig(maxOutputTokens = model.defaultMaxOutputTokens),
                promptCacheKey = sessionId
            )
            val textBuffer = StringBuilder()
            val localCalls = mutableListOf<ModelToolCall>()
            val providerExecutedCalls = mutableListOf<ModelToolCall>()
            val providerOutcomes = mutableMapOf<String, Pair<ModelToolCall, String?>>()
            val providerResultBuffers = mutableMapOf<String, StringBuilder>()
            var finishReason = FinishReason.STOP
            var stepUsage = TokenUsage(0, 0)
            var sawFinish = false

            client.stream(request).collect { event ->
                currentCoroutineContext().ensureActive()
                when (event) {
                    is ModelStreamEvent.TextDelta -> {
                        textBuffer.append(event.delta)
                        emit(AgentLoopEvent.TextDelta(event.delta))
                    }
                    is ModelStreamEvent.ReasoningDelta -> Unit
                    is ModelStreamEvent.ToolCallReady -> {
                        if (event.call.providerExecuted) {
                            providerExecutedCalls.add(event.call)
                            providerOutcomes[event.call.id] = event.call to event.providerResultJson
                            if (event.providerResultJson != null) {
                                providerResultBuffers[event.call.id] = StringBuilder(event.providerResultJson)
                            }
                            emit(AgentLoopEvent.ProviderToolObserved(event.call.id, event.call.name))
                        } else {
                            val requestId = requestIdsByCall.getOrPut(event.call.id) {
                                UUID.randomUUID().toString()
                            }
                            localCalls.add(event.call.copy(requestId = requestId))
                        }
                    }
                    is ModelStreamEvent.ProviderToolResult -> {
                        val call = providerExecutedCalls.firstOrNull { it.id == event.callId }
                        if (call != null) {
                            val buffer = providerResultBuffers.getOrPut(event.callId) { StringBuilder() }
                            if (event.isDelta) {
                                buffer.append(event.resultJson.orEmpty())
                                providerOutcomes[event.callId] = call to buffer.toString()
                            } else {
                                val finalResult = event.resultJson
                                    ?: buffer.toString().ifBlank { null }
                                providerOutcomes[event.callId] = call to finalResult
                            }
                        }
                    }
                    is ModelStreamEvent.UsageReported -> stepUsage = event.usage
                    is ModelStreamEvent.Finished -> {
                        sawFinish = true
                        finishReason = event.reason
                        stepUsage = event.usage ?: stepUsage
                    }
                }
            }
            check(sawFinish) { "El stream del modelo terminó sin Finished" }

            totalUsage = TokenUsage(
                inputTokens = totalUsage.inputTokens + stepUsage.inputTokens,
                outputTokens = totalUsage.outputTokens + stepUsage.outputTokens,
                cacheReadTokens = totalUsage.cacheReadTokens + stepUsage.cacheReadTokens,
                cacheWriteTokens = totalUsage.cacheWriteTokens + stepUsage.cacheWriteTokens,
                reasoningTokens = totalUsage.reasoningTokens + stepUsage.reasoningTokens
            )
            memory.recordUsage(sessionId, step, stepUsage)
            lastContextTokens = stepUsage.inputTokens + stepUsage.outputTokens

            val assistantMessageId = memory.appendMessage(
                sessionId,
                ChatMessage.Assistant(
                    text = textBuffer.toString().ifEmpty { null },
                    toolCalls = providerExecutedCalls + localCalls
                ),
                estimateTokens(textBuffer.toString())
            )

            providerOutcomes.values.forEach { (call, resultJson) ->
                ProviderExecutedRecorder.recordProviderExecutedOutcome(
                    memory = memory,
                    sessionId = sessionId,
                    call = call,
                    providerResultJson = resultJson
                )
            }

            if (finishReason == FinishReason.LENGTH || localCalls.isEmpty()) {
                // El uso de ESTE paso (contexto real). Antes se emitía la suma de todos los pasos,
                // que contaba el mismo contexto una y otra vez y pasaba de 1M con 60k reales.
                emit(AgentLoopEvent.StepCompleted(step, finishReason, stepUsage))
                return@flow
            }

            localCalls.forEach { emit(AgentLoopEvent.LocalToolDispatched(it.id, it.name, it.arguments.toString().take(4000))) }
            val context = ToolExecutionContext(
                sessionId = sessionId,
                projectId = projectId,
                projectRoot = projectRoot,
                agentProfile = agentProfile,
                messageId = assistantMessageId,
                subagentDepth = 0
            )
            val results = toolRuntime.runTools(localCalls, context, gate)
            for ((call, result) in results) {
                val success = result is ToolResult.Success
                val content = when (result) {
                    is ToolResult.Success -> result.outputJson
                    is ToolResult.Failure -> buildJsonObject {
                        put("error", SafeErrorSanitizer.sanitize(result.safeMessage))
                    }.toString()
                }
                emit(AgentLoopEvent.LocalToolCompleted(call.id, call.name, success, content.take(1500)))
                memory.appendMessage(
                    sessionId,
                    ChatMessage.ToolResult(call.id, call.name, content, isError = !success),
                    estimateTokens(content)
                )
            }
        }
        emit(AgentLoopEvent.Failed("Límite máximo de pasos alcanzado (${maxSteps})"))
    }.catch { error ->
        if (error is UserDeclinedCancellationException || error is CancellationException) throw error
        emit(AgentLoopEvent.Failed(userFacingError(error)))
    }

    private suspend fun maybeCompactAt75Percent(
        sessionId: String,
        model: ModelDescriptor,
        client: ModelClient,
        lastContextTokens: Int = 0
    ): Int? {
        if (client !is CompactCapableModelClient) return null
        val active = memory.loadActiveMessages(sessionId)
        if (active.size <= 4) return null
        val estimated = active.sumOf { message ->
            when (message) {
                is ChatMessage.System -> estimateTokens(message.text)
                is ChatMessage.User -> estimateTokens(message.text)
                is ChatMessage.Assistant -> estimateTokens(message.text.orEmpty())
                is ChatMessage.ToolResult -> estimateTokens(message.content)
            }
        }
        if (maxOf(estimated, lastContextTokens) < (model.contextWindowTokens * 75) / 100) return null
        val toCompact = active.dropLast(2)
        val result = client.compact(CompactRequest(model, toCompact, maxOutputTokens = 4096))
        memory.applyCompaction(sessionId, toCompact.size, result.summaryText)
        return toCompact.size
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)
}

/** Mensajes comprensibles para los fallos de red más comunes (antes solo se veía "timeout"). */
internal fun userFacingError(error: Throwable): String = when {
    error is java.net.SocketTimeoutException || error.cause is java.net.SocketTimeoutException ->
        "El modelo no respondió a tiempo. Prueba de nuevo o elige otro modelo más rápido."
    error is java.net.UnknownHostException || error.cause is java.net.UnknownHostException ->
        "Sin conexión a internet o proveedor inalcanzable."
    error is java.net.ConnectException -> "No se pudo conectar con el proveedor. Revisa tu conexión."
    else -> SafeErrorSanitizer.sanitize(error.message)
}

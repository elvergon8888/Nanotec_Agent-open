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
        var overflowRetries = 0
        val requestIdsByCall = mutableMapOf<String, String>()

        for (step in 1..maxSteps) {
            currentCoroutineContext().ensureActive()
            compactContext(sessionId, model, client, lastContextTokens, force = false)?.let {
                emit(AgentLoopEvent.ContextCompacted(it))
            }

            val request = ModelRequest(
                model = model,
                messages = (turnPrompt?.takeIf { it.isNotBlank() }?.let { listOf<ChatMessage>(ChatMessage.System(it)) }
                    ?: emptyList()) + pruneOldToolOutputs(memory.loadActiveMessages(sessionId)),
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

            try {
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // El proveedor rechazó el contexto por largo: se compacta a la fuerza y se reintenta el paso.
                if (isContextOverflow(e) && overflowRetries < 3) {
                    overflowRetries++
                    val n = compactContext(sessionId, model, client, Int.MAX_VALUE, force = true)
                    if (n != null) emit(AgentLoopEvent.ContextCompacted(n))
                    continue
                }
                throw e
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

    /**
     * Compacta el historial activo en un resumen. Antes dependía de CompactCapableModelClient, que
     * NINGÚN cliente implementaba: la compactación nunca se ejecutaba y el contexto crecía sin
     * límite hasta que el proveedor rechazaba la petición (HTTP 400 context_length).
     * Ahora el resumen lo genera el propio modelo por streaming.
     */
    private suspend fun compactContext(
        sessionId: String,
        model: ModelDescriptor,
        client: ModelClient,
        lastContextTokens: Int,
        force: Boolean
    ): Int? {
        val active = memory.loadActiveMessages(sessionId)
        if (active.size <= 4) return null
        if (!force) {
            val estimated = estimateContextTokens(pruneOldToolOutputs(active))
            val trigger = compactTriggerTokens(model.contextWindowTokens)
            if (maxOf(estimated, lastContextTokens) < trigger) return null
        }
        // Corte en un límite seguro: lo conservado no puede empezar con un ToolResult huérfano.
        var cut = (active.size - 6).coerceAtLeast(1)
        while (cut > 0 && active[cut] is ChatMessage.ToolResult) cut--
        if (cut <= 0) return null
        val toCompact = active.subList(0, cut)
        val summary = summarizeForCompaction(client, model, toCompact)
        if (summary.isBlank()) return null
        // loadActiveMessages antepone el resumen previo como System (no es una fila de la BD):
        // applyCompaction cuenta solo filas reales.
        val rows = toCompact.count { it !is ChatMessage.System }
        if (rows <= 0) return null
        memory.applyCompaction(sessionId, rows, summary)
        return rows
    }

    private suspend fun summarizeForCompaction(
        client: ModelClient,
        model: ModelDescriptor,
        messages: List<ChatMessage>
    ): String {
        // Transcripción en texto plano y recortada: evita romper pares tool_call/tool_result y que
        // la propia petición de resumen desborde la ventana.
        val budgetChars = (compactTriggerTokens(model.contextWindowTokens) * 4).coerceAtLeast(40_000)
        val lines = messages.map { m ->
            when (m) {
                is ChatMessage.System -> "[resumen previo] " + m.text.take(12_000)
                is ChatMessage.User -> "[user] " + m.text.take(8_000)
                is ChatMessage.Assistant -> "[assistant] " + m.text.orEmpty().take(4_000) +
                    m.toolCalls.joinToString("") { " <call ${it.name} ${it.arguments.toString().take(400)}>" }
                is ChatMessage.ToolResult -> "[tool ${m.toolName}${if (m.isError) " ERROR" else ""}] " + m.content.take(1_200)
            }
        }.toMutableList()
        var total = lines.sumOf { it.length }
        while (total > budgetChars && lines.size > 1) { total -= lines.removeAt(0).length }
        val prompt = "Resume esta conversación de trabajo de un agente para poder continuarla sin perder nada " +
            "importante: objetivo del usuario, decisiones tomadas, archivos y rutas tocados, comandos y resultados " +
            "relevantes, errores pendientes y próximos pasos. Sé denso y concreto.\n\n" + lines.joinToString("\n")
        val request = ModelRequest(
            model = model,
            messages = listOf(ChatMessage.User(prompt)),
            tools = emptyList(),
            generation = GenerationConfig(maxOutputTokens = 4096)
        )
        val out = StringBuilder()
        client.stream(request).collect { event ->
            if (event is ModelStreamEvent.TextDelta) out.append(event.delta)
        }
        return out.toString().trim()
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


/** Un resultado de herramienta recién producido nunca ocupa más que esto (p. ej. base64 de capturas). */
private const val MAX_TOOL_RESULT_CHARS = 60_000

/** Se conservan completos los resultados de herramientas más recientes hasta este presupuesto. */
private const val PROTECTED_TOOL_TOKENS = 40_000

internal fun compactTriggerTokens(contextWindow: Int): Int =
    minOf((contextWindow.toLong() * 70 / 100).toInt(), 700_000).coerceAtLeast(8_000)

internal fun estimateContextTokens(messages: List<ChatMessage>): Int = messages.sumOf { message ->
    when (message) {
        is ChatMessage.System -> message.text.length / 4
        is ChatMessage.User -> message.text.length / 4
        is ChatMessage.Assistant ->
            message.text.orEmpty().length / 4 + message.toolCalls.sumOf { it.arguments.toString().length / 4 }
        is ChatMessage.ToolResult -> message.content.length / 4
    }.coerceAtLeast(1)
}

/**
 * Igual que la poda de OpenCode: los resultados de herramientas antiguos se sustituyen por un
 * marcador (no destructivo: solo afecta a lo que se envía al modelo en este paso).
 */
internal fun pruneOldToolOutputs(messages: List<ChatMessage>): List<ChatMessage> {
    var kept = 0
    val out = ArrayList<ChatMessage>(messages.size)
    for (i in messages.indices.reversed()) {
        val m = messages[i]
        if (m is ChatMessage.ToolResult) {
            val capped = if (m.content.length > MAX_TOOL_RESULT_CHARS)
                m.content.take(MAX_TOOL_RESULT_CHARS) + "\n… (recortado: ${m.content.length} caracteres)"
            else m.content
            val tokens = capped.length / 4
            if (kept + tokens <= PROTECTED_TOOL_TOKENS) {
                kept += tokens
                out.add(if (capped === m.content) m else m.copy(content = capped))
            } else {
                out.add(m.copy(content = "[salida antigua omitida para ahorrar contexto: ${m.content.length} caracteres]"))
            }
        } else out.add(m)
    }
    out.reverse()
    return out
}

internal fun isContextOverflow(error: Throwable): Boolean {
    val text = generateSequence(error) { it.cause }.joinToString(" ") { it.message.orEmpty() }.lowercase()
    return "context_length" in text || "maximum context length" in text ||
        "context length exceeded" in text || "prompt is too long" in text ||
        "exceeds the context window" in text || "too many tokens" in text
}

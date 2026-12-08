package com.nanotec.core.agent

import com.nanotec.core.model.*
import com.nanotec.core.security.*
import com.nanotec.core.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class AgentLoopTest {
    private class FakeMemory : SessionMemoryPort {
        val messages = mutableListOf<ChatMessage>()
        val pending = mutableListOf<String>()
        var compactedCount = 0
        var contextLimit = 1000

        override suspend fun getContextWindowLimit(sessionId: String) = contextLimit
        override suspend fun loadActiveMessages(sessionId: String) = messages.toList()
        override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String {
            messages.add(message)
            return "msg-${messages.size}"
        }
        override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) {
            this.compactedCount += compactedCount
            val tail = messages.takeLast(2)
            messages.clear()
            messages.add(ChatMessage.System("Resumen: $summaryText"))
            messages.addAll(tail)
        }
        override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
        override suspend fun listPendingInputs(sessionId: String) = pending.toList()
        override suspend fun markInputDrained(sessionId: String, inputText: String) { pending.remove(inputText) }
    }

    private class FakeRegistry(private val client: ModelClient, private val window: Int = 1000) : ProviderRegistry {
        override fun clientFor(provider: ProviderKind) = client
        override suspend fun resolveModel(modelId: String) =
            ModelDescriptor(ProviderKind.OPENAI_COMPATIBLE, modelId, "https://api.example", window, 512, true, false)
    }

    @Test
    fun `handles local and providerExecuted tool calls plus compaction at 75 percent`() = runTest {
        val memory = FakeMemory().apply {
            repeat(5) { messages.add(ChatMessage.User("x".repeat(650))) }
        }
        val locallyExecuted = mutableListOf<String>()
        var stepNumber = 0
        var compactedCalled = false

        val client = object : CompactCapableModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override suspend fun compact(request: CompactRequest): CompactResult {
                compactedCalled = true
                return CompactResult("resumen compacto", TokenUsage(20, 10))
            }
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                stepNumber++
                if (stepNumber == 1) {
                    emit(ModelStreamEvent.ToolCallReady(
                        ModelToolCall("p1", "web_search", buildJsonObject {}, providerExecuted = true)
                    ))
                    emit(ModelStreamEvent.ToolCallReady(
                        ModelToolCall("l1", "read_file", buildJsonObject { put("path", "a.txt") })
                    ))
                    emit(ModelStreamEvent.Finished(FinishReason.TOOL_CALLS, TokenUsage(50, 20)))
                } else {
                    emit(ModelStreamEvent.TextDelta("Hecho"))
                    emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(30, 10)))
                }
            }
        }

        val gate = StrictAuthorizationGate(
            InMemoryRuleStore(), AuditLogSink {}, { PolicyEffect.ALLOW }, { _, _ -> true }
        )
        val runtime = ToolRuntimeExecutor { calls, _, _ ->
            calls.map { call ->
                locallyExecuted.add(call.name)
                call to ToolResult.Success("""{"ok":true}""")
            }
        }
        val loop = AgentLoop(memory, FakeRegistry(client), runtime, gate, { emptyList() })
        val events = loop.runTurn("s1", "p1", "/repo", "build", "ejecuta", "m1").toList()

        assertTrue(compactedCalled)
        assertEquals(listOf("read_file"), locallyExecuted)
        assertTrue(events.any { it is AgentLoopEvent.ProviderToolObserved && it.toolName == "web_search" })
        assertTrue(events.any { it is AgentLoopEvent.StepCompleted && it.finishReason == FinishReason.STOP })
    }

    @Test
    fun `propagates cancellation cleanly when interrupted`() = runTest {
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                throw CancellationException("Interrumpido")
            }
        }
        val gate = StrictAuthorizationGate(
            InMemoryRuleStore(), AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true }
        )
        val loop = AgentLoop(
            FakeMemory(), FakeRegistry(client),
            ToolRuntimeExecutor { _, _, _ -> emptyList() }, gate, { emptyList() }
        )
        var cancelled = false
        try {
            loop.runTurn("s1", null, null, "build", "hola", "m1").collect()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}

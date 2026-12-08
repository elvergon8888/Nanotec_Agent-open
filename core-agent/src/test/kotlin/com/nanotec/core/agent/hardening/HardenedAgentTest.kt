package com.nanotec.core.agent.hardening

import com.nanotec.core.agent.*
import com.nanotec.core.model.*
import com.nanotec.core.security.*
import com.nanotec.core.tools.ToolResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class HardenedAgentTest {
    private class TestMemory : SessionMemoryPort {
        val messages = mutableListOf<ChatMessage>()
        override suspend fun getContextWindowLimit(sessionId: String) = 10_000
        override suspend fun loadActiveMessages(sessionId: String) = messages.toList()
        override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String {
            messages.add(message)
            return "m-${messages.size}"
        }
        override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
        override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
        override suspend fun listPendingInputs(sessionId: String) = listOf("work")
        override suspend fun markInputDrained(sessionId: String, inputText: String) = Unit
    }

    private class Registry(private val client: ModelClient) : ProviderRegistry {
        override fun clientFor(provider: ProviderKind) = client
        override suspend fun resolveModel(modelId: String) = ModelDescriptor(
            ProviderKind.OPENAI_COMPATIBLE, modelId, "https://model.example", 10_000, 512, true, false
        )
    }

    private fun gate() = StrictAuthorizationGate(
        InMemoryRuleStore(), AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true }
    )

    @Test
    fun `production coordinator tracks concurrently created jobs and interrupts all`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                entered.complete(Unit)
                release.await()
                emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(1, 1)))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val loop = AgentLoop(
            TestMemory(), Registry(client),
            ToolRuntimeExecutor { _, _, _ -> emptyList() }, gate(), { emptyList() }
        )
        val coordinator = SessionExecutionCoordinator(TestMemory(), loop, scope)

        val jobs = coroutineScope {
            (1..12).map {
                async(Dispatchers.Default) {
                    coordinator.wake("s1", "p1", null, "build", "m1")
                }
            }.awaitAll()
        }
        entered.await()
        assertEquals(12, coordinator.activeJobCount("s1"))

        coordinator.interrupt("s1")
        coordinator.awaitIdle("s1")
        assertEquals(0, coordinator.activeJobCount("s1"))
        assertTrue(jobs.all { it.isCompleted })
        scope.cancel()
    }

    @Test
    fun `wake during interruption is rejected and accepted again after idle`() = runTest {
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val cleanupRelease = CompletableDeferred<Unit>()
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                started.complete(Unit)
                try {
                    release.await()
                } finally {
                    withContext(NonCancellable) { cleanupRelease.await() }
                }
                emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(1, 1)))
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val loop = AgentLoop(
            TestMemory(), Registry(client),
            ToolRuntimeExecutor { _, _, _ -> emptyList() }, gate(), { emptyList() }
        )
        val coordinator = SessionExecutionCoordinator(TestMemory(), loop, scope)
        coroutineScope {
            (1..6).map {
                async(Dispatchers.Default) { coordinator.wake("s1", "p1", null, "build", "m1") }
            }.awaitAll()
        }
        assertEquals(6, coordinator.activeJobCount("s1"))
        started.await()

        val interruption = async { coordinator.interrupt("s1") }
        while (coordinator.isAcceptingWake("s1")) yield()
        val rejected = coroutineScope {
            (1..4).map {
                async(Dispatchers.Default) {
                    runCatching { coordinator.wake("s1", "p1", null, "build", "m1") }.exceptionOrNull()
                }
            }.awaitAll()
        }
        assertTrue(rejected.all { it is CancellationException })
        cleanupRelease.complete(Unit)
        interruption.await()
        assertEquals(0, coordinator.activeJobCount("s1"))

        release.complete(Unit)
        coordinator.wake("s1", "p1", null, "build", "m1").join()
        coordinator.awaitIdle("s1")
        assertEquals(0, coordinator.activeJobCount("s1"))
        scope.cancel()
    }

    @Test
    fun `AgentLoop persists provider results and unavailable markers from stream`() = runTest {
        val memory = TestMemory()
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                emit(ModelStreamEvent.ToolCallReady(
                    ModelToolCall("c1", "web_search", buildJsonObject {}, providerExecuted = true),
                    providerResultJson = null
                ))
                emit(ModelStreamEvent.ProviderToolResult("c1", """{"hits":[""", isDelta = true))
                emit(ModelStreamEvent.ProviderToolResult("c1", """"a"]}""", isDelta = true))
                emit(ModelStreamEvent.ToolCallReady(
                    ModelToolCall("c2", "code_exec", buildJsonObject {}, providerExecuted = true),
                    providerResultJson = null
                ))
                emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(5, 2)))
            }
        }
        val loop = AgentLoop(
            memory, Registry(client),
            ToolRuntimeExecutor { _, _, _ -> emptyList() }, gate(), { emptyList() }
        )
        loop.runTurn("s1", "p1", null, "build", "hola", "m1").collect { }

        val results = memory.messages.filterIsInstance<ChatMessage.ToolResult>()
        assertEquals(2, results.size)
        assertEquals("""{"hits":["a"]}""", results[0].content)
        assertTrue(results[1].content.contains("resultUnavailable"))
        val assistantIndex = memory.messages.indexOfFirst { it is ChatMessage.Assistant }
        val firstResultIndex = memory.messages.indexOfFirst { it is ChatMessage.ToolResult }
        assertTrue(assistantIndex < firstResultIndex)
    }
}

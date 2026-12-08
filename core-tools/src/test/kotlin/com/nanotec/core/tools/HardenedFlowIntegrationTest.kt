package com.nanotec.core.tools

import com.nanotec.core.agent.*
import com.nanotec.core.mcp.*
import com.nanotec.core.mcp.hardening.*
import com.nanotec.core.model.*
import com.nanotec.core.security.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HardenedFlowIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class Memory : SessionMemoryPort {
        val messages = mutableListOf<ChatMessage>()
        override suspend fun getContextWindowLimit(sessionId: String) = 10_000
        override suspend fun loadActiveMessages(sessionId: String) = messages.toList()
        override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String {
            messages.add(message)
            return "m-${messages.size}"
        }
        override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
        override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
        override suspend fun listPendingInputs(sessionId: String) = emptyList<String>()
        override suspend fun markInputDrained(sessionId: String, inputText: String) = Unit
    }

    private class Models(private val client: ModelClient) : ProviderRegistry {
        override fun clientFor(provider: ProviderKind) = client
        override suspend fun resolveModel(modelId: String) = ModelDescriptor(
            ProviderKind.OPENAI_COMPATIBLE, modelId, "https://model.example", 10_000, 512, true, false
        )
    }

    private class FakeDevice : DeviceBridge {
        override suspend fun info() = buildJsonObject {}
        override suspend fun battery() = buildJsonObject {}
        override suspend fun wifi() = buildJsonObject {}
        override suspend fun bluetooth() = buildJsonObject {}
        override suspend fun location() = buildJsonObject {}
        override suspend fun camera() = buildJsonObject {}
        override suspend fun microphone() = buildJsonObject {}
        override suspend fun storage() = buildJsonObject {}
        override suspend fun sensors() = buildJsonObject {}
        override suspend fun notifications() = buildJsonObject {}
        override suspend fun apps() = buildJsonObject {}
        override suspend fun contacts() = buildJsonObject {}
        override suspend fun calendar() = buildJsonObject {}
        override suspend fun sms() = buildJsonObject {}
        override suspend fun callLog() = buildJsonObject {}
    }

    private suspend fun rules(): InMemoryRuleStore = InMemoryRuleStore().apply {
        listOf("mcp:call", "mcp:connect:srv", "mcp:srv:ping").forEachIndexed { index, action ->
            upsertRule(StoredPermissionRule(
                "r$index", RuleScope.PROJECT, "p1", action, "*", PolicyEffect.ALLOW, 1L, null
            ))
        }
    }

    private fun modelClient(): ModelClient {
        var step = 0
        return object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
                step++
                if (step == 1) {
                    emit(ModelStreamEvent.ToolCallReady(ModelToolCall(
                        id = "model-call-1",
                        name = "mcp_call",
                        arguments = buildJsonObject {
                            put("server", "srv")
                            put("tool", "ping")
                            putJsonObject("args") { put("value", 1) }
                        }
                    )))
                    emit(ModelStreamEvent.Finished(FinishReason.TOOL_CALLS, TokenUsage(5, 2)))
                } else {
                    emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(3, 1)))
                }
            }
        }
    }

    private fun runFlow(
        failAfterTransmit: Boolean
    ): Triple<Memory, List<AgentLoopEvent>, Triple<MutableList<String>, Int, Int>> = kotlinx.coroutines.runBlocking {
        val attemptsKeys = mutableListOf<String>()
        var attempts = 0
        var connections = 0
        val audit = object : AuditLogSink {
            override suspend fun append(record: AuditRecord) = Unit
        }
        val rules = rules()
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, audit, {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.DISCONNECTED)
                override suspend fun connect(config: McpServerConfig) {
                    connections++
                    state.value = McpConnectionState.READY
                }
                override suspend fun disconnect() { state.value = McpConnectionState.DISCONNECTED }
                override suspend fun sendRpc(method: String, params: JsonObject?) = sendRpcTracked(method, params) {}
                override suspend fun sendRpcTracked(
                    method: String,
                    params: JsonObject?,
                    onBeforeTransmit: suspend () -> Unit
                ): JsonObject {
                    attempts++
                    attemptsKeys += params?.get("_meta")?.jsonObject?.get("idempotencyKey")
                        ?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (attempts == 1) {
                        if (failAfterTransmit) onBeforeTransmit()
                        throw McpException.Transient("Fallo controlado")
                    }
                    onBeforeTransmit()
                    return buildJsonObject { put("ok", true) }
                }
            }
        }, maxReconnectRetries = 2, baseBackoffMs = 1L, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "ignored"))
        val ctx = ToolContext(
            sessionId = "s1",
            projectId = "p1",
            projectRoot = temp.newFolder("project"),
            agentProfile = "build",
            gate = gate,
            auditSink = audit,
            httpClient = OkHttpClient(),
            mcpClient = client,
            deviceBridge = FakeDevice(),
            runtimePermissions = { _ -> true },
            webSearchBackend = { _, _, _ -> "{}" }
        )
        val registry = ToolRegistry().apply { register(McpCallTool()) }
        val memory = Memory()
        val loop = AgentLoop(
            memory,
            Models(modelClient()),
            ToolRuntimeExecutor { calls, _, _ -> registry.runTools(calls, ctx) },
            gate,
            { emptyList() }
        )
        val events = loop.runTurn("s1", "p1", null, "build", "ejecuta", "m1").toList()
        Triple(memory, events, Triple(attemptsKeys, attempts, connections))
    }

    @Test
    fun `AgentLoop to MCP retries safely before transmission with same request key`() = runTest {
        val (memory, events, tracking) = runFlow(failAfterTransmit = false)
        val (keys, attempts, connections) = tracking
        assertEquals(2, attempts)
        assertEquals(2, connections)
        assertEquals(1, keys.toSet().size)
        assertTrue(keys.first().isNotBlank())
        assertTrue(events.any { it is AgentLoopEvent.StepCompleted })
        assertTrue(memory.messages.filterIsInstance<ChatMessage.ToolResult>().any {
            it.content.contains("ok") && !it.isError
        })
    }

    @Test
    fun `AgentLoop to MCP does not retry after ambiguous transmission`() = runTest {
        val (memory, events, tracking) = runFlow(failAfterTransmit = true)
        val (_, attempts, connections) = tracking
        assertEquals(1, attempts)
        assertEquals(1, connections)
        assertTrue(events.any { it is AgentLoopEvent.LocalToolCompleted && !it.success })
        assertTrue(memory.messages.filterIsInstance<ChatMessage.ToolResult>().any {
            it.isError && it.content.contains("ambiguo")
        })
    }

    @Test
    fun `McpCallTool denies before creating hardened transport`() = runTest {
        var created = false
        val audit = object : AuditLogSink {
            override suspend fun append(record: AuditRecord) = Unit
        }
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule(
                "outer", RuleScope.PROJECT, "p1", "mcp:call", "*", PolicyEffect.ALLOW, 1L, null
            ))
        }
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, audit, {
            created = true
            throw AssertionError("No debía crearse transporte")
        }, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "/bin/echo"))
        val ctx = ToolContext(
            "s1", "p1", temp.newFolder("deny"), "build", gate, audit, OkHttpClient(), client,
            FakeDevice(), { _ -> true }, { _, _, _ -> "{}" }, requestId = "deny-request"
        )
        val result = ToolRegistry().apply { register(McpCallTool()) }.execute("mcp_call", buildJsonObject {
            put("server", "srv")
            put("tool", "ping")
        }, ctx)
        assertTrue(result is ToolResult.Failure)
        assertFalse(created)
    }
}

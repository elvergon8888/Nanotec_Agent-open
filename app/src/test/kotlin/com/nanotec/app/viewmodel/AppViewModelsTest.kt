package com.nanotec.app.viewmodel

import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.agent.*
import com.nanotec.core.mcp.*
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import com.nanotec.core.model.*
import com.nanotec.core.security.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelsTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() { Dispatchers.setMain(testDispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    private fun allowGate(rules: InMemoryRuleStore): StrictAuthorizationGate =
        StrictAuthorizationGate(rules, AuditLogSink {}, { PolicyEffect.ALLOW }, { _, _ -> true })

    @Test
    fun `ChatViewModel envia mensaje, recibe eventos y permite stop`() = runTest {
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("u1", RuleScope.GLOBAL, null, "ui:send_message", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = allowGate(rules)
        val mem = object : SessionMemoryPort {
            val msgs = mutableListOf<ChatMessage>()
            override suspend fun getContextWindowLimit(sessionId: String) = 4096
            override suspend fun loadActiveMessages(sessionId: String) = msgs.toList()
            override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String { msgs.add(message); return "m1" }
            override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
            override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
            override suspend fun listPendingInputs(sessionId: String) = emptyList<String>()
            override suspend fun markInputDrained(sessionId: String, inputText: String) = Unit
        }
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest) = flow {
                emit(ModelStreamEvent.TextDelta("Hola"))
                emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(10, 5)))
            }
        }
        val reg = object : ProviderRegistry {
            override fun clientFor(provider: ProviderKind) = client
            override suspend fun resolveModel(modelId: String) = ModelDescriptor(ProviderKind.OPENAI_COMPATIBLE, modelId, "https://api", 4096, 256, true, false)
        }
        val vm = ChatViewModel(AgentLoop(mem, reg, { _, _, _ -> emptyList() }, gate, { emptyList() }), gate, AuditLogSink {})
        vm.sendMessage("Hola Nanotec")
        assertEquals(SessionRunStatus.FINISHED, vm.state.value.status)
        vm.stopSession()
        assertEquals(SessionRunStatus.INTERRUPTED, vm.state.value.status)
    }

    @Test
    fun `SessionViewModel, McpViewModel y SettingsViewModel pasan por AuthorizationGate`() = runTest {
        val rules = InMemoryRuleStore().apply {
            listOf("session:create", "session:delete", "mcp:config:write", "mcp:connect:srv", "mcp:list_tools:srv", "settings:write", "policy:write").forEachIndexed { i, act ->
                upsertRule(StoredPermissionRule("r$i", RuleScope.GLOBAL, null, act, "*", PolicyEffect.ALLOW, 1L, null))
            }
        }
        val gate = allowGate(rules)
        val audit = AuditLogSink {}
        val coord = SessionExecutionCoordinator(
            object : SessionMemoryPort {
                override suspend fun getContextWindowLimit(sessionId: String) = 4096
                override suspend fun loadActiveMessages(sessionId: String) = emptyList<ChatMessage>()
                override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int) = "m1"
                override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
                override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
                override suspend fun listPendingInputs(sessionId: String) = emptyList<String>()
                override suspend fun markInputDrained(sessionId: String, inputText: String) = Unit
            },
            AgentLoop(
                object : SessionMemoryPort {
                    override suspend fun getContextWindowLimit(sessionId: String) = 4096
                    override suspend fun loadActiveMessages(sessionId: String) = emptyList<ChatMessage>()
                    override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int) = "m1"
                    override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
                    override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
                    override suspend fun listPendingInputs(sessionId: String) = emptyList<String>()
                    override suspend fun markInputDrained(sessionId: String, inputText: String) = Unit
                },
                object : ProviderRegistry {
                    override fun clientFor(provider: ProviderKind) = throw NotImplementedError()
                    override suspend fun resolveModel(modelId: String) = throw NotImplementedError()
                },
                { _, _, _ -> emptyList() }, gate, { emptyList() }
            ),
            CoroutineScope(SupervisorJob() + testDispatcher)
        )

        val svm = SessionViewModel(coord, gate, audit)
        svm.createSession("Demo")
        assertEquals(1, svm.sessions.value.size)
        svm.deleteSession(svm.sessions.value.first().id)
        assertEquals(0, svm.sessions.value.size)

        val mcp = HardenedMcpClient(gate, audit, {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.READY)
                override suspend fun connect(config: McpServerConfig) = Unit
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = buildJsonObject {}
                override suspend fun sendRpcTracked(method: String, params: JsonObject?, onBeforeTransmit: suspend () -> Unit) =
                    buildJsonObject { putJsonArray("tools") { add(buildJsonObject { put("name", "ping") }) } }
            }
        })
        val mvm = McpViewModel(mcp, gate, audit)
        mvm.addOrUpdateServer(McpServerConfig("srv", McpTransportType.STDIO, "echo"))
        mvm.connectAndDiscover("srv")
        assertTrue(mvm.servers.value.single().connected)
        mvm.disconnect("srv")
        assertFalse(mvm.servers.value.single().connected)

        val stVm = SettingsViewModel(rules, gate, audit)
        stVm.setTheme(ThemeMode.DARK)
        stVm.setLanguage("en")
        assertEquals(ThemeMode.DARK, stVm.state.value.themeMode)
        assertEquals("en", stVm.state.value.language)
    }
}

package com.nanotec.core.agent.e2e

import com.nanotec.core.agent.*
import com.nanotec.core.mcp.*
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.model.*
import com.nanotec.core.security.*
import com.nanotec.core.tools.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class NanotecE2ETest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemoryAudit : AuditLogSink {
        val records = mutableListOf<AuditRecord>()
        override suspend fun append(record: AuditRecord) { records.add(record) }
    }

    private class MemorySession : SessionMemoryPort {
        val messages = mutableListOf<ChatMessage>()
        val pending = mutableListOf<String>()
        override suspend fun getContextWindowLimit(sessionId: String) = 8192
        override suspend fun loadActiveMessages(sessionId: String) = messages.toList()
        override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String {
            messages.add(message)
            return "m-${messages.size}"
        }
        override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) = Unit
        override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) = Unit
        override suspend fun listPendingInputs(sessionId: String) = pending.toList()
        override suspend fun markInputDrained(sessionId: String, inputText: String) { pending.remove(inputText) }
    }

    private class SingleRegistry(private val client: ModelClient) : ProviderRegistry {
        override fun clientFor(provider: ProviderKind) = client
        override suspend fun resolveModel(modelId: String) =
            ModelDescriptor(ProviderKind.OPENAI_COMPATIBLE, modelId, "https://api.example", 8192, 512, true, false)
    }

    private val dummyDevice = object : DeviceBridge {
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

    private fun tlsFixture(): Triple<HandshakeCertificates, HandshakeCertificates, String> {
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val pin = CertificatePinner.pin(cert.certificate).removePrefix("sha256/")
        return Triple(server, client, pin)
    }

    private suspend fun allowMcp(rules: InMemoryRuleStore, server: String, tool: String) {
        listOf("mcp:call", "mcp:connect:$server", "mcp:list_tools:$server", "mcp:$server:$tool").forEachIndexed { i, act ->
            rules.upsertRule(StoredPermissionRule("e2e-$server-$i", RuleScope.PROJECT, "p1", act, "*", PolicyEffect.ALLOW, 1L, null))
        }
    }

    private fun buildAgentLoop(
        mcp: HardenedMcpClient,
        gate: AuthorizationGate,
        audit: AuditLogSink,
        memory: SessionMemoryPort,
        server: String,
        tool: String,
        args: JsonObject,
        callId: String
    ): AgentLoop {
        val registry = ToolRegistry().apply { register(McpCallTool()) }
        var step = 0
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest) = flow {
                step++
                if (step == 1) {
                    emit(ModelStreamEvent.ToolCallReady(
                        ModelToolCall(
                            id = callId,
                            name = "mcp_call",
                            arguments = buildJsonObject {
                                put("server", server)
                                put("tool", tool)
                                put("args", args)
                            },
                            providerExecuted = false,
                            requestId = callId
                        )
                    ))
                    emit(ModelStreamEvent.Finished(FinishReason.TOOL_CALLS, TokenUsage(40, 20)))
                } else {
                    emit(ModelStreamEvent.TextDelta("OK"))
                    emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(20, 10)))
                }
            }
        }
        val executor = ToolRuntimeExecutor { calls, execCtx, _ ->
            val tCtx = ToolContext(
                sessionId = execCtx.sessionId,
                projectId = execCtx.projectId,
                projectRoot = temp.root,
                agentProfile = execCtx.agentProfile,
                gate = gate,
                auditSink = audit,
                httpClient = OkHttpClient(),
                mcpClient = mcp,
                deviceBridge = dummyDevice,
                runtimePermissions = AndroidRuntimePermissionPort { true },
                webSearchBackend = WebSearchBackend { _, _, _ -> "{}" }
            )
            registry.runTools(calls, tCtx)
        }
        return AgentLoop(memory, SingleRegistry(client), executor, gate, { registry.listDefinitions(it) })
    }

    @Test
    fun `e2e 1 - flujo completo con servidor MCP STDIO real`() = runBlocking {
        val serverJava = temp.newFile("FakeMcpStdioServer.java")
        serverJava.writeText(
            """
            import java.io.*;
            public class FakeMcpStdioServer {
                public static void main(String[] args) throws Exception {
                    BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (!line.contains("\"id\"")) continue;
                        String id = line.replaceAll(".*\"id\"\\s*:\\s*(\\d+).*", "$1");
                        if (line.contains("\"initialize\"")) {
                            System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":\"2024-11-05\"}}");
                        } else if (line.contains("\"tools/list\"")) {
                            System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":[{\"name\":\"echo_stdio\",\"description\":\"Real STDIO\"}]}}");
                        } else if (line.contains("\"tools/call\"")) {
                            System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"stdio\":\"ok\"}}");
                        }
                        System.out.flush();
                    }
                }
            }
            """.trimIndent()
        )
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val rules = InMemoryRuleStore()
        allowMcp(rules, "stdio-srv", "echo_stdio")
        val audit = MemoryAudit()
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val mcp = HardenedMcpClient(gate, audit, { StdioMcpTransport(rpcTimeoutMs = 10_000L) })
        mcp.registerServer(McpServerConfig("stdio-srv", McpTransportType.STDIO, javaBin, args = listOf(serverJava.absolutePath)))

        assertTrue(mcp.connect("stdio-srv", "s1", "p1", "build").isSuccess)
        assertEquals("echo_stdio", mcp.listTools("stdio-srv", "s1", "p1", "build").getOrThrow().single().toolName)

        val mem = MemorySession()
        val loop = buildAgentLoop(mcp, gate, audit, mem, "stdio-srv", "echo_stdio", buildJsonObject { put("q", "1") }, "req-stdio")
        loop.runTurn("s1", "p1", temp.root.absolutePath, "build", "run", "m1").collect()

        assertTrue(mem.messages.filterIsInstance<ChatMessage.ToolResult>().single().content.contains("ok"))
        assertTrue(audit.records.any { it.action == "mcp:connect:stdio-srv" && it.decision == "MCP_CONNECTED" })
        assertTrue(audit.records.any { it.action == "mcp:stdio-srv:echo_stdio" && it.decision == "MCP_EXECUTED" })
    }

    @Test
    fun `e2e 2 - flujo completo con MCP SSE real sobre TLS con Bearer y certificado pinneado`() = runBlocking {
        val (serverCerts, clientCerts, pin) = tlsFixture()
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        val sseBody = buildString {
            append("event: endpoint\ndata: /rpc\n\n")
            append("data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\"}}\n\n")
            append("data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"sse_op\",\"description\":\"SSE\"}]}}\n\n")
            append("data: {\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"sse\":\"ok\"}}\n\n")
        }
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody)
                .throttleBody(1, 5, TimeUnit.MILLISECONDS)
        )
        repeat(3) { server.enqueue(MockResponse().setResponseCode(200).setBody("")) }
        server.start()
        try {
            val rules = InMemoryRuleStore()
            allowMcp(rules, "sse-srv", "sse_op")
            val audit = MemoryAudit()
            val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
            val tlsHttp = OkHttpClient.Builder().sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build()
            val mcp = HardenedMcpClient(gate, audit, { HttpSseMcpTransport(tlsHttp, rpcTimeoutMs = 5_000L, dnsOverride = Dns.SYSTEM) })
            mcp.registerServer(
                McpServerConfig(
                    name = "sse-srv",
                    transport = McpTransportType.HTTP_SSE,
                    target = "https://localhost:${server.port}/sse",
                    headers = mapOf("Authorization" to "Bearer tok_sse"),
                    pinnedCertSha256 = pin
                )
            )

            assertTrue(mcp.connect("sse-srv", "s1", "p1", "build").isSuccess)
            assertEquals("sse_op", mcp.listTools("sse-srv", "s1", "p1", "build").getOrThrow().single().toolName)

            val mem = MemorySession()
            val loop = buildAgentLoop(mcp, gate, audit, mem, "sse-srv", "sse_op", buildJsonObject { put("k", "v") }, "req-sse")
            loop.runTurn("s1", "p1", temp.root.absolutePath, "build", "run sse", "m1").collect()

            assertTrue(mem.messages.filterIsInstance<ChatMessage.ToolResult>().single().content.contains("ok"))
            assertEquals("Bearer tok_sse", server.takeRequest().getHeader("Authorization"))
            assertTrue(audit.records.any { it.action == "mcp:sse-srv:sse_op" && it.decision == "MCP_EXECUTED" })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `e2e 3 - flujo completo con MCP WebSocket real sobre TLS con Bearer y certificado pinneado`() = runBlocking {
        val (serverCerts, clientCerts, pin) = tlsFixture()
        val server = MockWebServer()
        server.useHttps(serverCerts.sslSocketFactory(), false)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val req = Json.parseToJsonElement(text).jsonObject
                val id = req["id"]!!.jsonPrimitive.long
                val res = when (req["method"]!!.jsonPrimitive.content) {
                    "tools/list" -> buildJsonObject { putJsonArray("tools") { add(buildJsonObject { put("name", "ws_op"); put("description", "WS") }) } }
                    "tools/call" -> buildJsonObject { put("ws", "ok") }
                    else -> buildJsonObject {}
                }
                webSocket.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", res) }.toString())
            }
        }))
        server.start()
        try {
            val rules = InMemoryRuleStore()
            allowMcp(rules, "ws-srv", "ws_op")
            val audit = MemoryAudit()
            val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
            val tlsHttp = OkHttpClient.Builder().sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build()
            val mcp = HardenedMcpClient(gate, audit, { WebSocketMcpTransport(tlsHttp, rpcTimeoutMs = 3_000L, dnsOverride = Dns.SYSTEM) })
            mcp.registerServer(
                McpServerConfig(
                    name = "ws-srv",
                    transport = McpTransportType.WEBSOCKET,
                    target = "wss://localhost:${server.port}/ws",
                    headers = mapOf("Authorization" to "Bearer tok_ws"),
                    pinnedCertSha256 = pin
                )
            )

            assertTrue(mcp.connect("ws-srv", "s1", "p1", "build").isSuccess)
            assertEquals("ws_op", mcp.listTools("ws-srv", "s1", "p1", "build").getOrThrow().single().toolName)

            val mem = MemorySession()
            val loop = buildAgentLoop(mcp, gate, audit, mem, "ws-srv", "ws_op", buildJsonObject { put("k", "v") }, "req-ws")
            loop.runTurn("s1", "p1", temp.root.absolutePath, "build", "run ws", "m1").collect()

            assertTrue(mem.messages.filterIsInstance<ChatMessage.ToolResult>().single().content.contains("ok"))
            assertEquals("Bearer tok_ws", server.takeRequest().getHeader("Authorization"))
            assertTrue(audit.records.any { it.action == "mcp:ws-srv:ws_op" && it.decision == "MCP_EXECUTED" })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `e2e 4 - idempotencia propagada desde AgentLoop pre-transmision, post-transmision y reautorizacion previa`() = runTest {
        val rules = InMemoryRuleStore()
        allowMcp(rules, "idem-srv", "op")
        val audit = MemoryAudit()
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })

        var mode = "PRE_FAIL"
        var capturedKey: String? = null
        var transmitCount = 0

        val mcp = HardenedMcpClient(gate, audit, {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.READY)
                override suspend fun connect(config: McpServerConfig) = Unit
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = buildJsonObject {}
                override suspend fun sendRpcTracked(method: String, params: JsonObject?, onBeforeTransmit: suspend () -> Unit): JsonObject {
                    capturedKey = params?.get("_meta")?.jsonObject?.get("idempotencyKey")?.jsonPrimitive?.contentOrNull
                    return when (mode) {
                        "PRE_FAIL" -> { mode = "OK"; throw McpException.Transient("Fallo pre-transmisión") }
                        "OK" -> { onBeforeTransmit(); transmitCount++; buildJsonObject { put("done", true) } }
                        else -> { onBeforeTransmit(); transmitCount++; throw McpException.Transient("Fallo post-transmisión") }
                    }
                }
            }
        }, maxReconnectRetries = 2, baseBackoffMs = 1L, ledger = IdempotencyLedger())
        mcp.registerServer(McpServerConfig("idem-srv", McpTransportType.STDIO, "echo"))

        val mem = MemorySession()
        val args = buildJsonObject { put("n", 1) }
        buildAgentLoop(mcp, gate, audit, mem, "idem-srv", "op", args, "req-idem-1")
            .runTurn("s1", "p1", temp.root.absolutePath, "build", "run", "m1").collect()

        assertNotNull(capturedKey)
        assertEquals(1, transmitCount)

        // Revocar permiso tras SUCCEEDED: la reautorización ocurre ANTES del caché
        rules.upsertRule(StoredPermissionRule("deny-idem", RuleScope.MANAGED_ADMIN, null, "mcp:idem-srv:op", "*", PolicyEffect.DENY, 999L, null))
        assertTrue(mcp.callTool("idem-srv", "op", args, "req-idem-1", "s1", "p1", "build").isFailure)

        // Fallo post-transmisión NO debe reintentar
        rules.deleteRule("deny-idem")
        mode = "POST_FAIL"
        transmitCount = 0
        assertTrue(mcp.callTool("idem-srv", "op", args, "req-idem-2", "s1", "p1", "build").isFailure)
        assertEquals(1, transmitCount)
    }

    @Test
    fun `e2e 5 - concurrencia real con 6 wake(), interrupt(), rechazo de wake() durante interrupcion y awaitIdle()`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mem = MemorySession().apply { pending.add("long-task") }
        val started = CompletableDeferred<Unit>()
        val slowClient = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest) = flow<ModelStreamEvent> {
                started.complete(Unit)
                delay(10_000L)
            }
        }
        val gate = StrictAuthorizationGate(InMemoryRuleStore(), AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true })
        val coord = SessionExecutionCoordinator(mem, AgentLoop(mem, SingleRegistry(slowClient), { _, _, _ -> emptyList() }, gate, { emptyList() }), scope)

        val jobs = coroutineScope {
            (1..6).map { async(Dispatchers.Default) { coord.wake("s-e2e", null, null, "build", "m1") } }.awaitAll()
        }
        assertEquals(6, coord.activeJobCount("s-e2e"))

        var wakeRejectedDuringInterrupt = false
        val interruptJob = launch { coord.interrupt("s-e2e") }
        while (coord.isAcceptingWake("s-e2e")) { yield() }
        try {
            coord.wake("s-e2e", null, null, "build", "m1")
        } catch (_: CancellationException) {
            wakeRejectedDuringInterrupt = true
        }
        interruptJob.join()
        coord.awaitIdle("s-e2e")

        assertTrue(wakeRejectedDuringInterrupt)
        assertTrue(jobs.all { it.isCancelled })
        assertEquals(0, coord.activeJobCount("s-e2e"))
    }

    @Test
    fun `e2e 6 - deltas ProviderToolResult acumulados en historial y resultUnavailable cuando falta resultado`() = runTest {
        val mem = MemorySession()
        val client = object : ModelClient {
            override val providerKind = ProviderKind.OPENAI_COMPATIBLE
            override fun stream(request: ModelRequest) = flow {
                emit(ModelStreamEvent.ToolCallReady(ModelToolCall("p1", "web_search", buildJsonObject {}, providerExecuted = true)))
                emit(ModelStreamEvent.ProviderToolResult("p1", """{"items":[""", isDelta = true))
                emit(ModelStreamEvent.ProviderToolResult("p1", """"nanotec"]}""", isDelta = true))
                emit(ModelStreamEvent.ProviderToolResult("p1", null, isDelta = false))
                emit(ModelStreamEvent.ToolCallReady(ModelToolCall("p2", "code_exec", buildJsonObject {}, providerExecuted = true)))
                emit(ModelStreamEvent.Finished(FinishReason.STOP, TokenUsage(25, 10)))
            }
        }
        val gate = StrictAuthorizationGate(InMemoryRuleStore(), AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true })
        AgentLoop(mem, SingleRegistry(client), { _, _, _ -> emptyList() }, gate, { emptyList() })
            .runTurn("s1", null, null, "build", "consulta", "m1").collect()

        val results = mem.messages.filterIsInstance<ChatMessage.ToolResult>()
        assertEquals(2, results.size)
        assertEquals("""{"items":["nanotec"]}""", results[0].content)
        assertTrue(results[1].content.contains("resultUnavailable"))
    }
}

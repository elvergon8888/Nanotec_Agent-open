package com.nanotec.core.mcp.hardening

import com.nanotec.core.mcp.*
import com.nanotec.core.security.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HardenedMcpTest {

    private class MemoryAudit : AuditLogSink {
        val records = mutableListOf<AuditRecord>()
        override suspend fun append(record: AuditRecord) { records.add(record) }
    }

    @Test
    fun `hueco 2 - connect and listTools fail cleanly without starting transport when gate denies`() = runTest {
        var transportCreated = false
        val gate = StrictAuthorizationGate(InMemoryRuleStore(), MemoryAudit(), { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, MemoryAudit(), {
            transportCreated = true
            throw AssertionError("No debía instanciar ni iniciar transporte")
        }, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "/bin/echo"))

        assertTrue(client.connect("srv", "s1", "p1", "build").isFailure)
        assertTrue(client.listTools("srv", "s1", "p1", "build").isFailure)
        assertFalse(transportCreated)
    }

    @Test
    fun `hueco 1 - callTool idempotency prevents duplicate execution and returns cached result`() = runTest {
        var rpcCalls = 0
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("c1", RuleScope.PROJECT, "p1", "mcp:connect:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("t1", RuleScope.PROJECT, "p1", "mcp:srv:create", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, MemoryAudit(), { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, MemoryAudit(), {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.READY)
                override suspend fun connect(config: McpServerConfig) = Unit
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = buildJsonObject {}
                override suspend fun sendRpcTracked(method: String, params: JsonObject?, onBeforeTransmit: suspend () -> Unit): JsonObject {
                    onBeforeTransmit()
                    rpcCalls++
                    return buildJsonObject { put("id", 42) }
                }
            }
        }, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.WEBSOCKET, "wss://mcp.example"))

        val args = buildJsonObject { put("name", "item") }
        val r1 = client.callTool("srv", "create", args, "req-1", "s1", "p1", "build")
        val r2 = client.callTool("srv", "create", args, "req-1", "s1", "p1", "build")

        assertTrue(r1.isSuccess)
        assertEquals(r1.getOrNull(), r2.getOrNull())
        assertEquals(1, rpcCalls) // jamás se duplicó la ejecución
    }

    @Test
    fun `hueco 3 - timeout cleans pending correlation entry and retries listTools`() = runTest {
        val corr = SafeJsonRpcCorrelation()
        val (id, _) = corr.allocate("tools/list")
        var timedOut = false
        try {
            corr.awaitWithCleanup(id, timeoutMs = 10L) {
                delay(100L)
            }
        } catch (_: TimeoutCancellationException) {
            timedOut = true
        }
        assertTrue(timedOut)
        assertEquals(0, corr.pendingCount()) // sin fugas en pending

        // Verifica reintento automático de listTools tras TimeoutCancellationException
        var attempts = 0
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("c1", RuleScope.PROJECT, "p1", "mcp:connect:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("l1", RuleScope.PROJECT, "p1", "mcp:list_tools:srv", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, MemoryAudit(), { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, MemoryAudit(), {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.READY)
                override suspend fun connect(config: McpServerConfig) = Unit
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = buildJsonObject {}
                override suspend fun sendRpcTracked(method: String, params: JsonObject?, onBeforeTransmit: suspend () -> Unit): JsonObject {
                    attempts++
                    if (attempts == 1) {
                        val (rid, _) = corr.allocate(method)
                        return corr.awaitWithCleanup(rid, 5L) { delay(50L) }
                    }
                    return buildJsonObject { putJsonArray("tools") {} }
                }
            }
        }, maxReconnectRetries = 2, baseBackoffMs = 1L, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.HTTP_SSE, "https://mcp.example/sse"))

        val listRes = client.listTools("srv", "s1", "p1", "build")
        assertTrue(listRes.isSuccess)
        assertEquals(2, attempts)
    }
}

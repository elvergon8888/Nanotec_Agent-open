package com.nanotec.core.mcp

import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.security.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class McpClientTest {
    private class MemoryAudit : AuditLogSink {
        val records = mutableListOf<AuditRecord>()
        override suspend fun append(record: AuditRecord) { records.add(record) }
    }

    @Test
    fun `production client retries pre-send and revalidates cached idempotent results`() = runTest {
        var failFirstList = true
        var connectCount = 0
        var toolCalls = 0
        val factory: (McpServerConfig) -> HardenedMcpTransport = {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.DISCONNECTED)
                override suspend fun connect(config: McpServerConfig) {
                    connectCount++
                    state.value = McpConnectionState.READY
                }
                override suspend fun disconnect() { state.value = McpConnectionState.DISCONNECTED }
                override suspend fun sendRpc(method: String, params: JsonObject?) =
                    sendRpcTracked(method, params) {}
                override suspend fun sendRpcTracked(
                    method: String,
                    params: JsonObject?,
                    onBeforeTransmit: suspend () -> Unit
                ): JsonObject {
                    if (method == "tools/list") {
                        if (failFirstList) {
                            failFirstList = false
                            throw McpException.Transient("Caída antes de transmitir")
                        }
                        onBeforeTransmit()
                        return buildJsonObject {
                            put("tools", buildJsonArray {
                                add(buildJsonObject { put("name", "ping") })
                            })
                        }
                    }
                    onBeforeTransmit()
                    toolCalls++
                    return buildJsonObject { put("pong", true) }
                }
            }
        }
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("c1", RuleScope.PROJECT, "p1", "mcp:connect:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("l1", RuleScope.PROJECT, "p1", "mcp:list_tools:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("t1", RuleScope.PROJECT, "p1", "mcp:srv:ping", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val audit = MemoryAudit()
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, audit, factory, maxReconnectRetries = 2, baseBackoffMs = 1L, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.WEBSOCKET, "wss://mcp.example"))

        val tools = client.listTools("srv", "s1", "p1", "build").getOrThrow()
        assertEquals(1, tools.size)
        assertTrue(connectCount >= 2)

        val args = buildJsonObject { put("host", "1.1.1.1") }
        val first = client.callTool("srv", "ping", args, "request-1", "s1", "p1", "build")
        assertTrue(first.isSuccess)
        assertEquals(1, toolCalls)

        rules.deleteRule("t1")
        val revoked = client.callTool("srv", "ping", args, "request-1", "s1", "p1", "build")
        assertTrue(revoked.isFailure)
        assertEquals(1, toolCalls)
    }

    @Test
    fun `pre-send failure releases key so the same request can succeed later`() = runTest {
        var attempts = 0
        val audit = MemoryAudit()
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("c1", RuleScope.PROJECT, "p1", "mcp:connect:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("t1", RuleScope.PROJECT, "p1", "mcp:srv:ping", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, audit, {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.READY)
                override suspend fun connect(config: McpServerConfig) = Unit
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = sendRpcTracked(method, params) {}
                override suspend fun sendRpcTracked(
                    method: String,
                    params: JsonObject?,
                    onBeforeTransmit: suspend () -> Unit
                ): JsonObject {
                    attempts++
                    if (attempts == 1) throw McpException.Transient("Fallo antes de transmitir")
                    onBeforeTransmit()
                    return buildJsonObject { put("ok", true) }
                }
            }
        }, maxReconnectRetries = 0, baseBackoffMs = 1L, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "ignored"))
        val args = buildJsonObject {}

        assertTrue(client.callTool("srv", "ping", args, "retryable", "s1", "p1", "build").isFailure)
        assertTrue(client.callTool("srv", "ping", args, "retryable", "s1", "p1", "build").isSuccess)
        assertEquals(2, attempts)
    }

    @Test
    fun `connect and listTools propagate cancellation`() = runTest {
        val audit = MemoryAudit()
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("c1", RuleScope.PROJECT, "p1", "mcp:connect:srv", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("l1", RuleScope.PROJECT, "p1", "mcp:list_tools:srv", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val client = HardenedMcpClient(gate, audit, {
            object : HardenedMcpTransport {
                override val state = MutableStateFlow(McpConnectionState.DISCONNECTED)
                override suspend fun connect(config: McpServerConfig): Unit =
                    throw CancellationException("Cancelación solicitada")
                override suspend fun disconnect() = Unit
                override suspend fun sendRpc(method: String, params: JsonObject?) = buildJsonObject {}
                override suspend fun sendRpcTracked(
                    method: String,
                    params: JsonObject?,
                    onBeforeTransmit: suspend () -> Unit
                ): JsonObject = buildJsonObject {}
            }
        }, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "ignored"))

        var connectCancelled = false
        try {
            client.connect("srv", "s1", "p1", "build")
        } catch (_: CancellationException) {
            connectCancelled = true
        }
        var listCancelled = false
        try {
            client.listTools("srv", "s1", "p1", "build")
        } catch (_: CancellationException) {
            listCancelled = true
        }
        assertTrue(connectCancelled)
        assertTrue(listCancelled)
    }
}

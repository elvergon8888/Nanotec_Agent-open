package com.nanotec.core.mcp.hardening

import com.nanotec.core.mcp.*
import com.nanotec.core.security.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IdempotencyLedgerTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `ledger survives restart and enforces TTL and LRU limit`() = runTest {
        var now = 0L
        val path = temp.newFile("ledger.json").toPath()
        fun ledger() = IdempotencyLedger(path, ttlMs = 100L, maxEntries = 2, clockMs = { now })

        val first = ledger()
        assertNull(first.acquireOrGet("a"))
        first.markSucceeded("a", "result-a")
        assertNull(first.acquireOrGet("b"))
        first.markTransmitted("b")

        val restarted = ledger()
        assertEquals("result-a", (restarted.acquireOrGet("a") as IdempotencyState.Succeeded).resultJson)
        assertEquals(IdempotencyState.TransmittedAmbiguous, restarted.acquireOrGet("b"))

        now = 101L
        assertEquals(0, restarted.entryCountForTest())

        now = 200L
        restarted.acquireOrGet("c")
        restarted.acquireOrGet("d")
        restarted.acquireOrGet("e")
        assertEquals(2, restarted.entryCountForTest())
        assertFalse(restarted.isPreSend("c"))
        assertTrue(restarted.isPreSend("d"))
        assertTrue(restarted.isPreSend("e"))
    }

    @Test
    fun `same request id is isolated by session and project`() = runTest {
        var calls = 0
        val audit = object : AuditLogSink {
            override suspend fun append(record: AuditRecord) = Unit
        }
        val rules = InMemoryRuleStore().apply {
            listOf("mcp:connect:srv", "mcp:srv:ping").forEachIndexed { index, action ->
                upsertRule(StoredPermissionRule(
                    "g$index", RuleScope.GLOBAL, null, action, "*", PolicyEffect.ALLOW, 1L, null
                ))
            }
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
                    onBeforeTransmit()
                    calls++
                    return buildJsonObject { put("call", calls) }
                }
            }
        }, ledger = IdempotencyLedger(storagePath = null))
        client.registerServer(McpServerConfig("srv", McpTransportType.STDIO, "ignored"))
        val args = buildJsonObject {}

        val first = client.callTool("srv", "ping", args, "shared", "session-1", "project-1", "build")
        val second = client.callTool("srv", "ping", args, "shared", "session-2", "project-2", "build")
        val replay = client.callTool("srv", "ping", args, "shared", "session-1", "project-1", "build")

        assertEquals("""{"call":1}""", first.getOrThrow())
        assertEquals("""{"call":2}""", second.getOrThrow())
        assertEquals(first.getOrThrow(), replay.getOrThrow())
        assertEquals(2, calls)
    }
}

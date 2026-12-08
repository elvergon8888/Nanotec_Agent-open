package com.nanotec.core.tools

import com.nanotec.core.mcp.*
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.security.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CoreToolsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class MemoryAudit : AuditLogSink {
        val records = mutableListOf<AuditRecord>()
        override suspend fun append(record: AuditRecord) { records.add(record) }
    }

    private fun buildContext(
        root: File,
        rules: InMemoryRuleStore,
        audit: MemoryAudit,
        allowRuntimePerms: Boolean = true
    ): ToolContext {
        val gate = StrictAuthorizationGate(rules, audit, { PolicyEffect.DENY }, { _, _ -> true })
        val mcp = HardenedMcpClient(gate, audit, {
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
                    return buildJsonObject { put("ok", true) }
                }
            }
        }, ledger = IdempotencyLedger(storagePath = null)).apply { registerServer(McpServerConfig("srv", McpTransportType.STDIO, "echo")) }
        val device = object : DeviceBridge {
            override suspend fun info() = buildJsonObject { put("abi", "arm64-v8a") }
            override suspend fun battery() = buildJsonObject { put("level", 88) }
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
        return ToolContext(
            sessionId = "s1",
            projectId = "p1",
            projectRoot = root,
            agentProfile = "build",
            gate = gate,
            auditSink = audit,
            httpClient = OkHttpClient.Builder().dns(McpPinnedPublicDns()).followRedirects(false).build(),
            mcpClient = mcp,
            deviceBridge = device,
            runtimePermissions = object : AndroidRuntimePermissionPort {
                override suspend fun ensurePermission(androidPermission: String) = allowRuntimePerms
            },
            webSearchBackend = WebSearchBackend { query, _, _ ->
                buildJsonObject { put("query", query) }.toString()
            },
            requestId = "core-tools-request"
        )
    }

    private fun buildRegistry(): ToolRegistry = ToolRegistry().apply {
        registerAll(
            ReadFileTool(), WriteFileTool(), EditFileTool(), ListDirTool(), GlobTool(), GrepTool(),
            ShellTool(), GitStatusTool(), GitDiffTool(), GitCommitTool(), GitLogTool(),
            WebFetchTool(), WebSearchTool(), McpCallTool()
        )
        DeviceToolsFactory.createAll().forEach { register(it) }
    }

    @Test
    fun `registry lists tools and file tools require authorization`() = runTest {
        val root = temp.newFolder("proj")
        val rules = InMemoryRuleStore()
        val audit = MemoryAudit()
        val ctx = buildContext(root, rules, audit)
        val registry = buildRegistry()

        assertEquals(29, registry.listDefinitions().size)
        assertTrue(registry.listDefinitions().any { it.name == "read_file" })
        assertTrue(registry.execute("write_file", buildJsonObject {
            put("path", "a.txt"); put("content", "hi")
        }, ctx) is ToolResult.Failure)

        rules.upsertRule(StoredPermissionRule("w1", RuleScope.PROJECT, "p1", "fs:write", "*", PolicyEffect.ALLOW, 1L, null))
        rules.upsertRule(StoredPermissionRule("r1", RuleScope.PROJECT, "p1", "fs:read", "*", PolicyEffect.ALLOW, 1L, null))
        assertTrue(registry.execute("write_file", buildJsonObject {
            put("path", "a.txt"); put("content", "hola")
        }, ctx) is ToolResult.Success)
        assertTrue(registry.execute("edit_file", buildJsonObject {
            put("path", "a.txt"); put("old_string", "hola"); put("new_string", "mundo")
        }, ctx) is ToolResult.Success)
        val read = registry.execute("read_file", buildJsonObject { put("path", "a.txt") }, ctx) as ToolResult.Success
        assertTrue(read.dataJson.contains("mundo"))
    }

    @Test
    fun `shell git web mcp and device tools enforce gates`() = runTest {
        val root = temp.newFolder("proj2")
        val rules = InMemoryRuleStore()
        val audit = MemoryAudit()
        val ctx = buildContext(root, rules, audit, allowRuntimePerms = false)
        val registry = buildRegistry()

        assertTrue(registry.execute("shell", buildJsonObject { put("command", "echo hi") }, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("git_status", buildJsonObject {}, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("git_commit", buildJsonObject { put("message", "init") }, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("web_fetch", buildJsonObject { put("url", "https://example.com") }, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("web_search", buildJsonObject { put("query", "kotlin") }, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("mcp_call", buildJsonObject {
            put("server", "srv"); put("tool", "ping")
        }, ctx) is ToolResult.Failure)
        assertTrue(registry.execute("device_info", buildJsonObject {}, ctx) is ToolResult.Failure)

        listOf("shell:exec", "git:read", "net:search", "mcp:call", "mcp:connect:srv", "mcp:srv:ping", "device:battery", "device:location")
            .forEachIndexed { index, action ->
                rules.upsertRule(StoredPermissionRule("a$index", RuleScope.PROJECT, "p1", action, "*", PolicyEffect.ALLOW, 1L, null))
            }
        assertTrue(registry.execute("shell", buildJsonObject {
            put("command", "echo ok"); put("timeout", 5000)
        }, ctx) is ToolResult.Success)
        assertTrue(registry.execute("web_search", buildJsonObject { put("query", "nanotec") }, ctx) is ToolResult.Success)
        assertTrue(registry.execute("mcp_call", buildJsonObject {
            put("server", "srv"); put("tool", "ping")
        }, ctx) is ToolResult.Success)
        assertTrue(registry.execute("device_battery", buildJsonObject {}, ctx) is ToolResult.Success)
        assertTrue(registry.execute("device_location", buildJsonObject {}, ctx) is ToolResult.Failure)
        assertTrue(audit.records.isNotEmpty())
    }
}

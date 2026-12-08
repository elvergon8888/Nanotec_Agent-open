package com.nanotec.app

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nanotec.app.mcp.McpLoadResult
import com.nanotec.app.mcp.McpServerEntry
import com.nanotec.app.mcp.McpServerStore
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.mcp.hardening.IdempotencyState
import com.nanotec.core.security.NioCompat
import com.nanotec.core.security.*
import com.nanotec.core.tools.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Fase 1 (NA-001/NA-002): se ejecuta en el runtime REAL de Android (API 29 en CI). Si alguna ruta
 * volviera a usar Files.readString/writeString/Path.of aparecería aquí un NoSuchMethodError.
 */
@RunWith(AndroidJUnit4::class)
class Api29CompatInstrumentedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun workDir() = File(context.filesDir, "compat-" + UUID.randomUUID()).apply { mkdirs() }

    @Test
    fun nioCompatRoundTripOnDevice() {
        val file = File(workDir(), "t.txt").toPath()
        val text = "áéí 日本語 🚀\r\nfin"
        NioCompat.writeUtf8(file, text)
        assertEquals(text, NioCompat.readUtf8(file))
        assertNotNull(NioCompat.pathOf("a", "b"))
    }

    @Test
    fun writeAndEditToolsWorkOnDevice() = runBlocking {
        val root = File(workDir(), "proj").apply { mkdirs() }
        val backups = File(workDir(), "backups")
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("w", RuleScope.PROJECT, "p1", "fs:write", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("r", RuleScope.PROJECT, "p1", "fs:read", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true })
        val reg = ToolRegistry().apply { registerAll(WriteFileTool(), EditFileTool(), ReadFileTool()) }
        val ctx = ToolContext(
            sessionId = "s", projectId = "p1", projectRoot = root, agentProfile = "build", gate = gate,
            auditSink = AuditLogSink {}, httpClient = OkHttpClient(),
            mcpClient = com.nanotec.core.mcp.hardening.HardenedMcpClient(gate, AuditLogSink {}, { throw NotImplementedError() }),
            deviceBridge = object : DeviceBridge {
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
            },
            runtimePermissions = AndroidRuntimePermissionPort { true },
            webSearchBackend = WebSearchBackend { _, _, _ -> "{}" },
            requestId = "r", backupDir = backups
        )
        val w = reg.execute("write_file", buildJsonObject { put("path", "a.txt"); put("content", "hola ñ 🚀") }, ctx)
        assertTrue(w.toString(), w is ToolResult.Success)
        val e = reg.execute("edit_file", buildJsonObject { put("path", "a.txt"); put("old_string", "hola"); put("new_string", "adiós") }, ctx)
        assertTrue(e.toString(), e is ToolResult.Success)
        val r = reg.execute("read_file", buildJsonObject { put("path", "a.txt") }, ctx) as ToolResult.Success
        assertTrue(r.dataJson.contains("adiós ñ 🚀"))
        assertTrue(backups.listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun idempotencyLedgerPersistsAcrossRestartOnDevice() = runBlocking {
        val path = File(workDir(), "ledger.json").toPath()
        val first = IdempotencyLedger(storagePath = path)
        assertNull(first.acquireOrGet("k"))
        first.markSucceeded("k", """{"ok":1}""")
        val second = IdempotencyLedger(storagePath = path)
        assertEquals(IdempotencyState.Succeeded("""{"ok":1}"""), second.acquireOrGet("k"))
    }

    @Test
    fun mcpServerStorePersistsAndRecoversOnDevice() {
        val file = File(workDir(), "mcp.json")
        val entries = listOf(McpServerEntry("bridge", "http://127.0.0.1:8765/mcp", McpTransportType.HTTP_STREAMABLE, false, true, true))
        McpServerStore(file).save(entries)
        assertEquals(McpLoadResult.Loaded(entries), McpServerStore(file).load())
        file.writeText("{corrupto")
        assertTrue(McpServerStore(file).load() is McpLoadResult.Corrupt)
    }

    @Test
    fun runsOnAtLeastApi29() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
    }
}

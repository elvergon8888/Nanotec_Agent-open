package com.nanotec.core.tools

import com.nanotec.core.mcp.McpServerConfig
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.security.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Fase 1 (NA-001/NA-003): lectura, escritura y edición reales sin APIs NIO ausentes en Android 10. */
class FileToolsCompatTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var backups: File
    private lateinit var ctx: ToolContext
    private val registry = ToolRegistry().apply { registerAll(ReadFileTool(), WriteFileTool(), EditFileTool()) }

    @Before
    fun setUp() {
        root = temp.newFolder("proj")
        backups = temp.newFolder("backups")
        val rules = InMemoryRuleStore().apply {
            kotlinx.coroutines.runBlocking {
                upsertRule(StoredPermissionRule("w", RuleScope.PROJECT, "p1", "fs:write", "*", PolicyEffect.ALLOW, 1L, null))
                upsertRule(StoredPermissionRule("r", RuleScope.PROJECT, "p1", "fs:read", "*", PolicyEffect.ALLOW, 1L, null))
            }
        }
        val gate = StrictAuthorizationGate(rules, AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true })
        ctx = ToolContext(
            sessionId = "s1", projectId = "p1", projectRoot = root, agentProfile = "build", gate = gate,
            auditSink = AuditLogSink {}, httpClient = OkHttpClient(),
            mcpClient = HardenedMcpClient(gate, AuditLogSink {}, { throw NotImplementedError() }, ledger = IdempotencyLedger(storagePath = null))
                .apply { registerServer(McpServerConfig("srv", McpTransportType.STDIO, "echo")) },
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
            requestId = "req", backupDir = backups
        )
    }

    private suspend fun write(path: String, content: String) =
        registry.execute("write_file", buildJsonObject { put("path", path); put("content", content) }, ctx)

    private suspend fun edit(path: String, old: String, new: String, all: Boolean = false) =
        registry.execute("edit_file", buildJsonObject {
            put("path", path); put("old_string", old); put("new_string", new); put("replace_all", all)
        }, ctx)

    private suspend fun read(path: String) =
        registry.execute("read_file", buildJsonObject { put("path", path) }, ctx)

    private fun noTemporaries() = assertTrue(
        "quedaron temporales: " + root.walkTopDown().filter { it.name.contains(".tmp.") }.toList(),
        root.walkTopDown().none { it.name.contains(".tmp.") }
    )

    @Test
    fun `escribe y lee UTF-8 con acentos y emoji`() = runTest {
        val text = "áéíóú ñ 日本語 🚀\nsegunda línea"
        assertTrue(write("u.txt", text) is ToolResult.Success)
        assertEquals(text, String(Files.readAllBytes(File(root, "u.txt").toPath()), Charsets.UTF_8))
        val r = read("u.txt") as ToolResult.Success
        assertTrue(r.dataJson.contains("日本語 🚀"))
        noTemporaries()
    }

    @Test
    fun `archivo grande dentro del limite se escribe y el que lo excede se rechaza`() = runTest {
        val big = "x".repeat(4_900_000)
        assertTrue(write("big.txt", big) is ToolResult.Success)
        assertEquals(4_900_000L, File(root, "big.txt").length())

        assertTrue(write("too-big.txt", "y".repeat(5 * 1024 * 1024 + 1)) is ToolResult.Failure)
        assertFalse(File(root, "too-big.txt").exists())
        noTemporaries()
    }

    @Test
    fun `edita una vez, con replace_all, y rechaza coincidencias ambiguas`() = runTest {
        write("e.txt", "uno dos uno")
        assertTrue(edit("e.txt", "uno", "UNO") is ToolResult.Failure) // ambiguo: aparece 2 veces
        assertEquals("uno dos uno", File(root, "e.txt").readText())

        assertTrue(edit("e.txt", "dos", "DOS") is ToolResult.Success)
        assertEquals("uno DOS uno", File(root, "e.txt").readText())

        assertTrue(edit("e.txt", "uno", "1", all = true) is ToolResult.Success)
        assertEquals("1 DOS 1", File(root, "e.txt").readText())
        assertTrue(edit("e.txt", "no existe", "x") is ToolResult.Failure)
        noTemporaries()
    }

    @Test
    fun `preserva saltos de linea CRLF al editar`() = runTest {
        File(root, "crlf.txt").writeBytes("a\r\nb\r\nc\r\n".toByteArray())
        assertTrue(edit("crlf.txt", "b\nc", "B\nC") is ToolResult.Success)
        assertEquals("a\r\nB\r\nC\r\n", String(File(root, "crlf.txt").readBytes(), Charsets.UTF_8))
    }

    @Test
    fun `no edita ni corrompe un archivo que no es UTF-8`() = runTest {
        val latin1 = byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte(), 0x20, 0x78)
        File(root, "l1.txt").writeBytes(latin1)
        assertTrue(edit("l1.txt", "x", "y") is ToolResult.Failure)
        assertArrayEquals(latin1, File(root, "l1.txt").readBytes())
        noTemporaries()
    }

    @Test
    fun `no edita archivos por encima del limite de tamano`() = runTest {
        val big = "a".repeat(5 * 1024 * 1024 + 10)
        File(root, "huge.txt").writeText(big)
        assertTrue(edit("huge.txt", "a", "b") is ToolResult.Failure)
        assertEquals(big.length.toLong(), File(root, "huge.txt").length())
        noTemporaries()
    }

    @Test
    fun `rechaza path traversal y rutas absolutas`() = runTest {
        assertTrue(write("../fuera.txt", "x") is ToolResult.Failure)
        assertTrue(write("a/../../fuera2.txt", "x") is ToolResult.Failure)
        assertTrue(write(File(temp.root, "abs.txt").absolutePath, "x") is ToolResult.Failure)
        assertFalse(File(temp.root, "fuera.txt").exists())
        assertFalse(File(temp.root, "fuera2.txt").exists())
        assertFalse(File(temp.root, "abs.txt").exists())
    }

    @Test
    fun `rechaza escribir a traves de enlaces simbolicos`() = runTest {
        val outside = temp.newFolder("outside")
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        assertTrue(write("link/x.txt", "x") is ToolResult.Failure)
        assertFalse(File(outside, "x.txt").exists())
    }

    @Test
    fun `respalda la version anterior fuera del proyecto`() = runTest {
        write("b.txt", "v1")
        write("b.txt", "v2") // sobrescritura
        edit("b.txt", "v2", "v3")
        val saved = backups.listFiles { f -> f.name.endsWith(".bak") }!!.map { it.readText() }.sorted()
        assertEquals(listOf("v1", "v2"), saved)
        assertTrue(backups.walkTopDown().none { it.absolutePath.startsWith(root.absolutePath) })
        assertTrue(root.walkTopDown().none { it.name.endsWith(".bak") })
    }
}

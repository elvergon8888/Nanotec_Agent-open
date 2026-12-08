package com.nanotec.app.mcp

import com.nanotec.core.mcp.McpTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class McpServerStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val sample = listOf(
        McpServerEntry("opencode-bridge", "http://127.0.0.1:8765/mcp", McpTransportType.HTTP_STREAMABLE, false, true, true),
        McpServerEntry("termux", "http://127.0.0.1:9000/sse", McpTransportType.HTTP_SSE, true, false, false)
    )

    @Test
    fun `sin archivo es Missing y no un error`() {
        assertEquals(McpLoadResult.Missing, McpServerStore(temp.root.resolve("mcp.json")).load())
    }

    @Test
    fun `guardar y recargar conserva todos los campos`() {
        McpServerStore(temp.root.resolve("mcp.json")).save(sample)
        assertEquals(McpLoadResult.Loaded(sample), McpServerStore(temp.root.resolve("mcp.json")).load())
    }

    @Test
    fun `el archivo no contiene tokens ni cabeceras de autorizacion`() {
        val file = temp.root.resolve("mcp.json")
        McpServerStore(file).save(sample)
        val text = file.readText().lowercase()
        assertFalse(text.contains("token"))
        assertFalse(text.contains("bearer"))
        assertFalse(text.contains("authorization"))
    }

    @Test
    fun `archivo corrupto se aparta como copia y se informa`() {
        val file = temp.root.resolve("mcp.json")
        file.writeText("[{ no es json")
        val result = McpServerStore(file, clockMs = { 123L }).load()
        assertTrue(result is McpLoadResult.Corrupt)
        val name = (result as McpLoadResult.Corrupt).quarantinedAs
        assertEquals("mcp.json.corrupt-123", name)
        assertEquals("[{ no es json", temp.root.resolve(name!!).readText())
        assertFalse(file.exists())
    }

    @Test
    fun `fallo de guardado lanza excepcion no deja temporales y no toca otros archivos`() {
        val good = temp.root.resolve("mcp.json")
        McpServerStore(good).save(sample)
        val before = good.readText()

        // Un directorio con el nombre del destino impide el reemplazo.
        val blockedTarget = temp.newFolder("bloqueado").resolve("mcp.json").also { it.mkdirs() }
        try {
            McpServerStore(blockedTarget).save(sample)
            fail("debía lanzar IOException")
        } catch (e: IOException) {
            // esperado: el fallo es visible, no se oculta
        }
        assertEquals(before, good.readText())
        assertTrue(temp.root.walkTopDown().none { it.name.contains(".tmp.") })
    }
}

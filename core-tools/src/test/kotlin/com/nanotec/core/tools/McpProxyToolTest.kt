package com.nanotec.core.tools

import com.nanotec.core.mcp.McpRemoteTool
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpProxyToolTest {
    @Test
    fun `nombre valido y esquema normalizado`() {
        val tool = McpProxyTool(McpRemoteTool("opencode bridge", "fs.read", "lee", buildJsonObject {}))
        assertEquals("opencode_bridge_fs_read", tool.name)
        assertTrue(tool.inputSchema.containsKey("properties"))
        assertEquals("object", tool.inputSchema["type"].toString().trim('"'))
    }

    @Test
    fun `formatea contenido de texto y propaga isError`() {
        val ok = McpProxyTool.formatResult("""{"content":[{"type":"text","text":"hola"},{"type":"text","text":"mundo"}]}""")
        assertEquals("hola\nmundo", ok)
        try {
            McpProxyTool.formatResult("""{"content":[{"type":"text","text":"boom"}],"isError":true}""")
            fail("debía fallar")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("boom"))
        }
    }
}

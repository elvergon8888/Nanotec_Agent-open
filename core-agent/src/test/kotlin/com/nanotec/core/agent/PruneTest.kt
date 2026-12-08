package com.nanotec.core.agent

import com.nanotec.core.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PruneTest {
    private fun tool(i: Int, size: Int) = ChatMessage.ToolResult("c$i", "t", "x".repeat(size), false)

    @Test
    fun `poda salidas antiguas y conserva las recientes`() {
        val msgs = (1..30).map { tool(it, 20_000) } // 5k tokens c/u => 150k tokens
        val out = pruneOldToolOutputs(msgs)
        assertEquals(30, out.size)
        assertTrue((out.first() as ChatMessage.ToolResult).content.startsWith("[salida antigua omitida"))
        assertEquals(20_000, (out.last() as ChatMessage.ToolResult).content.length)
        assertTrue(estimateContextTokens(out) < 60_000)
    }

    @Test
    fun `detecta desbordes de contexto del proveedor`() {
        assertTrue(isContextOverflow(RuntimeException("HTTP 400: maximum context length is 1000000 tokens")))
        assertTrue(!isContextOverflow(RuntimeException("timeout")))
    }
}

package com.nanotec.core.mcp

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StdioHardeningIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `real stdio timeout closes process and clears pending correlation`() {
        val script = temp.newFile("silent-mcp.sh").apply {
            writeText("#!/bin/sh\nwhile IFS= read -r line; do\n  :\ndone\n")
        }
        assertTrue(script.setExecutable(true))
        val transport = StdioMcpTransport(rpcTimeoutMs = 150L)

        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking {
                transport.connect(McpServerConfig("silent", McpTransportType.STDIO, script.absolutePath))
            }
        }
        assertEquals(0, transport.pendingRpcCount())
    }
}

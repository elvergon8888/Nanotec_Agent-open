package com.nanotec.app.mcp

import com.nanotec.core.mcp.McpServerConfig
import com.nanotec.core.mcp.McpTransportType

/**
 * Termux es exclusivamente un servidor MCP externo opcional.
 * La ausencia o desinstalación de Termux jamás impide iniciar ni operar Nanotec.
 */
object OptionalTermuxMcpPreset {
    fun buildOptionalConfig(
        endpointUrl: String = "http://127.0.0.1:8765/sse",
        bearerToken: String? = null
    ): McpServerConfig = McpServerConfig(
        name = "termux-optional",
        transport = McpTransportType.HTTP_SSE,
        target = endpointUrl,
        headers = bearerToken?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()
    )
}

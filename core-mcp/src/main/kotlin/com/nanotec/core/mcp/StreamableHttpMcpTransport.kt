package com.nanotec.core.mcp

import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Transporte MCP "Streamable HTTP" (especificación 2025-03-26): cada mensaje JSON-RPC es un POST
 * al endpoint único (p. ej. http://127.0.0.1:8765/mcp); la respuesta llega como JSON o como un
 * stream SSE. Es el transporte que usan OpenCode MCP Bridge y la mayoría de servidores actuales.
 */
class StreamableHttpMcpTransport(
    private val baseHttp: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val rpcTimeoutMs: Long = 120_000L,
    private val dnsOverride: Dns? = null
) : HardenedMcpTransport {
    private val _state = MutableStateFlow(McpConnectionState.DISCONNECTED)
    override val state: StateFlow<McpConnectionState> = _state

    private val hub = SafeJsonRpcCorrelation()
    private var http: OkHttpClient = baseHttp
    private var target: String = ""
    private var headers: Map<String, String> = emptyMap()

    @Volatile
    private var sessionId: String? = null

    fun pendingRpcCount(): Int = hub.pendingCount()

    override suspend fun connect(config: McpServerConfig) {
        _state.value = McpConnectionState.CONNECTING
        http = buildSecureHttp(baseHttp, config, dnsOverride)
        target = config.target
        headers = config.headers
        sessionId = null
        try {
            sendRpc("initialize", buildJsonObject {
                put("protocolVersion", "2025-03-26")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") { put("name", "nanotec-agent"); put("version", "0.5") }
            })
            // Notificación obligatoria tras initialize; el servidor responde 202 sin cuerpo.
            withContext(Dispatchers.IO) {
                post(buildJsonObject {
                    put("jsonrpc", "2.0"); put("method", "notifications/initialized")
                }.toString(), expectResponse = false)
            }
            _state.value = McpConnectionState.READY
        } catch (error: Throwable) {
            _state.value = McpConnectionState.FAILED
            throw error
        }
    }

    override suspend fun disconnect() {
        val sid = sessionId
        sessionId = null
        hub.failAll(McpException.Transient("MCP desconectado"))
        _state.value = McpConnectionState.DISCONNECTED
        if (sid != null && target.isNotEmpty()) {
            // Cierre de sesión best-effort (DELETE); algunos servidores no lo soportan.
            runCatching {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(target).delete().header("Mcp-Session-Id", sid)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }.build()
                    http.newCall(req).execute().close()
                }
            }
        }
    }

    override suspend fun sendRpc(method: String, params: JsonObject?): JsonObject =
        sendRpcTracked(method, params) {}

    override suspend fun sendRpcTracked(
        method: String,
        params: JsonObject?,
        onBeforeTransmit: suspend () -> Unit
    ): JsonObject {
        val (id, payload) = hub.allocate(method, params)
        return hub.awaitWithCleanup(id, rpcTimeoutMs) {
            onBeforeTransmit()
            withContext(Dispatchers.IO) { post(payload, expectResponse = true) }
        }
    }

    private fun post(payload: String, expectResponse: Boolean) {
        val hadSession = sessionId != null
        val request = Request.Builder().url(target)
            .apply {
                headers.forEach { (key, value) -> header(key, value) }
                header("Accept", "application/json, text/event-stream")
                sessionId?.let { header("Mcp-Session-Id", it) }
            }
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                // Sesión caducada (servidor reiniciado): transitorio para que el cliente reconecte.
                if (response.code == 404 && hadSession) throw McpException.Transient("Sesión MCP expirada")
                throw mapTransportFailure(response.code, null)
            }
            response.header("Mcp-Session-Id")?.let { sessionId = it }
            if (!expectResponse) return
            val body = response.body ?: return
            val contentType = response.header("Content-Type").orEmpty()
            if (contentType.contains("text/event-stream")) {
                val source = body.source()
                val data = StringBuilder()
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) {
                            val message = data.toString()
                            data.clear()
                            hub.complete(message, json)
                            // Fin del stream en cuanto llega la respuesta (result/error) a nuestra petición.
                            val obj = runCatching { json.parseToJsonElement(message).jsonObject }.getOrNull()
                            if (obj != null && (obj.containsKey("result") || obj.containsKey("error"))) break
                        }
                    } else if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            } else {
                val text = body.string()
                if (text.isNotBlank()) hub.complete(text, json)
            }
        }
    }
}

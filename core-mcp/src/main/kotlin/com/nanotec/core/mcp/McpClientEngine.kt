package com.nanotec.core.mcp

import com.nanotec.core.mcp.hardening.HardenedMcpTransport
import com.nanotec.core.security.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URI

enum class McpTransportType { STDIO, HTTP_SSE, WEBSOCKET, ATTACHED, HTTP_STREAMABLE }
enum class McpConnectionState { DISCONNECTED, CONNECTING, READY, FAILED }

data class McpServerConfig(
    val name: String,
    val transport: McpTransportType,
    val target: String,
    val args: List<String> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val pinnedCertSha256: String? = null,
    /** Permite destinos de red local (LAN). Loopback (127.0.0.1/localhost) se permite siempre: lo escribió el usuario. */
    val allowLocalNetwork: Boolean = false
)

data class McpRemoteTool(
    val serverName: String,
    val toolName: String,
    val description: String,
    val inputSchema: JsonObject
)

sealed class McpException(
    override val message: String,
    val isTransient: Boolean,
    cause: Throwable? = null
) : Exception(message, cause) {
    class Transient(msg: String, cause: Throwable? = null) : McpException(msg, true, cause)
    class Fatal(msg: String, cause: Throwable? = null) : McpException(msg, false, cause)
}

interface McpTransport {
    val state: StateFlow<McpConnectionState>
    suspend fun connect(config: McpServerConfig)
    suspend fun disconnect()
    suspend fun sendRpc(method: String, params: JsonObject? = null): JsonObject
}

class McpPinnedPublicDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    private val pinned = PinnedPublicDns(delegate)
    override fun lookup(hostname: String): List<InetAddress> = pinned.lookup(hostname)
}

class StdioMcpTransport(
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val rpcTimeoutMs: Long = 15_000L
) : HardenedMcpTransport {
    private val _state = MutableStateFlow(McpConnectionState.DISCONNECTED)
    override val state: StateFlow<McpConnectionState> = _state
    private val hub = SafeJsonRpcCorrelation()
    private val writeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var readerJob: Job? = null

    fun pendingRpcCount(): Int = hub.pendingCount()

    override suspend fun connect(config: McpServerConfig) {
        _state.value = McpConnectionState.CONNECTING
        try {
            val builder = ProcessBuilder(listOf(config.target) + config.args)
            builder.environment().clear()
            builder.environment()["LANG"] = "C.UTF-8"
            val started = builder.start()
            process = started
            writer = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
            readerJob = scope.launch {
                try {
                    started.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { if (it.isNotBlank()) hub.complete(it, json) }
                    }
                } catch (error: Exception) {
                    hub.failAll(McpException.Transient("STDIO cerrado", error))
                } finally {
                    _state.value = McpConnectionState.DISCONNECTED
                }
            }
            sendRpc("initialize", buildJsonObject {
                put("protocolVersion", "2024-11-05")
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "nanotec")
                    put("version", "0.1.0")
                }
            })
            writeMutex.withLock {
                writer?.apply {
                    write(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "notifications/initialized")
                    }.toString())
                    newLine()
                    flush()
                }
            }
            _state.value = McpConnectionState.READY
        } catch (error: Throwable) {
            disconnect()
            throw error
        }
    }

    override suspend fun disconnect() {
        readerJob?.cancel()
        runCatching { writer?.close() }
        process?.destroyForcibly()
        process = null
        writer = null
        hub.failAll(McpException.Transient("STDIO desconectado"))
        _state.value = McpConnectionState.DISCONNECTED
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
            writeMutex.withLock {
                val output = writer ?: throw McpException.Transient("STDIO no conectado")
                onBeforeTransmit()
                output.write(payload)
                output.newLine()
                output.flush()
            }
        }
    }
}

class HttpSseMcpTransport(
    private val baseHttp: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val rpcTimeoutMs: Long = 15_000L,
    private val dnsOverride: Dns? = null
) : HardenedMcpTransport {
    private val _state = MutableStateFlow(McpConnectionState.DISCONNECTED)
    override val state: StateFlow<McpConnectionState> = _state
    private val hub = SafeJsonRpcCorrelation()
    private var http: OkHttpClient = baseHttp
    private var eventSource: EventSource? = null

    @Volatile
    private var postEndpoint: String? = null
    private var headers: Map<String, String> = emptyMap()

    fun pendingRpcCount(): Int = hub.pendingCount()

    override suspend fun connect(config: McpServerConfig) {
        _state.value = McpConnectionState.CONNECTING
        http = buildSecureHttp(baseHttp, config, dnsOverride)
        headers = config.headers
        val ready = CompletableDeferred<String>()
        val request = Request.Builder().url(config.target)
            .apply { headers.forEach { (key, value) -> header(key, value) } }.build()
        eventSource = EventSources.createFactory(http).newEventSource(request, object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                if (type == "endpoint") {
                    val resolved = URL(URL(config.target), data.trim()).toString()
                    postEndpoint = resolved
                    ready.complete(resolved)
                } else {
                    hub.complete(data, json)
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                _state.value = McpConnectionState.FAILED
                val error = mapTransportFailure(response?.code, t)
                if (!ready.isCompleted) ready.completeExceptionally(error)
                hub.failAll(error)
            }
        })
        try {
            withTimeout(10_000L) { ready.await() }
            sendRpc("initialize", buildJsonObject { put("protocolVersion", "2024-11-05") })
            _state.value = McpConnectionState.READY
        } catch (error: Throwable) {
            disconnect()
            throw error
        }
    }

    override suspend fun disconnect() {
        eventSource?.cancel()
        eventSource = null
        hub.failAll(McpException.Transient("HTTP+SSE desconectado"))
        _state.value = McpConnectionState.DISCONNECTED
    }

    override suspend fun sendRpc(method: String, params: JsonObject?): JsonObject =
        sendRpcTracked(method, params) {}

    override suspend fun sendRpcTracked(
        method: String,
        params: JsonObject?,
        onBeforeTransmit: suspend () -> Unit
    ): JsonObject {
        val url = postEndpoint ?: throw McpException.Transient("Endpoint SSE no disponible")
        val (id, payload) = hub.allocate(method, params)
        return hub.awaitWithCleanup(id, rpcTimeoutMs) {
            val request = Request.Builder().url(url)
                .apply { headers.forEach { (key, value) -> header(key, value) } }
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            onBeforeTransmit()
            withContext(Dispatchers.IO) {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw mapTransportFailure(response.code, null)
                }
            }
        }
    }
}

class WebSocketMcpTransport(
    private val baseHttp: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val rpcTimeoutMs: Long = 15_000L,
    private val dnsOverride: Dns? = null
) : HardenedMcpTransport {
    private val _state = MutableStateFlow(McpConnectionState.DISCONNECTED)
    override val state: StateFlow<McpConnectionState> = _state
    private val hub = SafeJsonRpcCorrelation()
    private var webSocket: WebSocket? = null

    fun pendingRpcCount(): Int = hub.pendingCount()

    override suspend fun connect(config: McpServerConfig) {
        _state.value = McpConnectionState.CONNECTING
        val http = buildSecureHttp(baseHttp, config, dnsOverride)
        val opened = CompletableDeferred<Unit>()
        val request = Request.Builder().url(config.target)
            .apply { config.headers.forEach { (key, value) -> header(key, value) } }.build()
        webSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
            override fun onMessage(webSocket: WebSocket, text: String) { hub.complete(text, json) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _state.value = McpConnectionState.FAILED
                val error = mapTransportFailure(response?.code, t)
                if (!opened.isCompleted) opened.completeExceptionally(error)
                hub.failAll(error)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _state.value = McpConnectionState.DISCONNECTED
                hub.failAll(McpException.Transient("WebSocket cerrado"))
            }
        })
        try {
            withTimeout(10_000L) { opened.await() }
            sendRpc("initialize", buildJsonObject { put("protocolVersion", "2024-11-05") })
            _state.value = McpConnectionState.READY
        } catch (error: Throwable) {
            disconnect()
            throw error
        }
    }

    override suspend fun disconnect() {
        webSocket?.close(1000, "Cerrado por Nanotec")
        webSocket = null
        hub.failAll(McpException.Transient("WebSocket desconectado"))
        _state.value = McpConnectionState.DISCONNECTED
    }

    override suspend fun sendRpc(method: String, params: JsonObject?): JsonObject =
        sendRpcTracked(method, params) {}

    override suspend fun sendRpcTracked(
        method: String,
        params: JsonObject?,
        onBeforeTransmit: suspend () -> Unit
    ): JsonObject {
        val socket = webSocket ?: throw McpException.Transient("WebSocket no conectado")
        val (id, payload) = hub.allocate(method, params)
        return hub.awaitWithCleanup(id, rpcTimeoutMs) {
            onBeforeTransmit()
            if (!socket.send(payload)) throw McpException.Transient("Error enviando frame WebSocket")
        }
    }
}

internal fun buildSecureHttp(
    base: OkHttpClient,
    config: McpServerConfig,
    dnsOverride: Dns? = null
): OkHttpClient {
    val host = runCatching { URI(config.target).host }.getOrNull().orEmpty()
    val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    val builder = base.newBuilder()
        .dns(dnsOverride ?: if (loopback || config.allowLocalNetwork) Dns.SYSTEM else McpPinnedPublicDns())
        .followRedirects(false)
        .followSslRedirects(false)
    config.pinnedCertSha256?.let { pin ->
        val host = URI(config.target).host
        builder.certificatePinner(CertificatePinner.Builder().add(host, "sha256/$pin").build())
    }
    return builder.build()
}

internal fun mapTransportFailure(statusCode: Int?, throwable: Throwable?): McpException {
    if (throwable is SecurityException) {
        return McpException.Fatal(SafeErrorSanitizer.sanitize(throwable.message), throwable)
    }
    if (throwable is SocketTimeoutException || throwable is IOException) {
        return McpException.Transient("Fallo de red MCP", throwable)
    }
    return when (statusCode) {
        401, 403 -> McpException.Fatal("Rechazo HTTP MCP ($statusCode): revisa el token")
        404 -> McpException.Fatal("MCP no encontrado (404): revisa la URL (suele terminar en /mcp)")
        400 -> McpException.Fatal("Rechazo HTTP MCP (400)")
        429, in 500..599 -> McpException.Transient("Error temporal HTTP MCP ($statusCode)")
        else -> McpException.Transient("Error de transporte MCP")
    }
}

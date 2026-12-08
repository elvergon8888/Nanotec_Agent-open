package com.nanotec.core.mcp.hardening

import com.nanotec.core.mcp.*
import com.nanotec.core.security.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface HardenedMcpTransport : McpTransport {
    suspend fun sendRpcTracked(
        method: String,
        params: JsonObject?,
        onBeforeTransmit: suspend () -> Unit
    ): JsonObject
}

/** Cliente MCP productivo con autorización, correlación segura e idempotencia pre/post transmisión. */
class HardenedMcpClient(
    private val gate: AuthorizationGate,
    private val auditSink: AuditLogSink,
    private val transportFactory: (McpServerConfig) -> HardenedMcpTransport,
    private val maxReconnectRetries: Int = 2,
    private val baseBackoffMs: Long = 100L,
    private val ledger: IdempotencyLedger = IdempotencyLedger()
) {
    private val configs = ConcurrentHashMap<String, McpServerConfig>()
    private val transports = ConcurrentHashMap<String, HardenedMcpTransport>()
    private val connectMutexes = ConcurrentHashMap<String, Mutex>()

    init {
        require(maxReconnectRetries >= 0) { "maxReconnectRetries no puede ser negativo" }
        require(baseBackoffMs >= 0) { "baseBackoffMs no puede ser negativo" }
    }

    fun registerServer(config: McpServerConfig) { configs[config.name] = config }

    fun unregisterServer(name: String) { configs.remove(name) }

    fun registeredServers(): Set<String> = configs.keys.toSet()

    fun stateOf(name: String): McpConnectionState =
        transports[name]?.state?.value ?: McpConnectionState.DISCONNECTED

    /** Cierra y olvida el transporte (para reconectar con una configuración nueva). */
    suspend fun disconnectServer(name: String) {
        transports.remove(name)?.let { runCatching { it.disconnect() } }
    }

    suspend fun connect(
        server: String,
        sessionId: String,
        projectId: String?,
        agentProfile: String
    ): Result<Unit> {
        val config = configs[server] ?: return Result.failure(McpException.Fatal("Servidor no registrado"))
        val resource = "mcp-server://$server/${config.transport.name}:${config.target}"
        val action = "mcp:connect:$server"
        val token = authorizeAndConsumeOrFail(
            sessionId, projectId, agentProfile, action, resource, "Conectar MCP $server"
        ).getOrElse { return Result.failure(it) }

        return try {
            connectMutexes.computeIfAbsent(server) { Mutex() }.withLock {
                val transport = transports.computeIfAbsent(server) { transportFactory(config) }
                if (transport.state.value != McpConnectionState.READY) transport.connect(config)
            }
            audit(sessionId, action, resource, "MCP_CONNECTED", token.tokenId)
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            audit(sessionId, action, resource, "MCP_CONNECT_FAILED", token.tokenId)
            val mapped = error as? McpException
                ?: McpException.Transient(SafeErrorSanitizer.sanitize(error.message), error)
            Result.failure(mapped)
        }
    }

    suspend fun listTools(
        server: String,
        sessionId: String,
        projectId: String?,
        agentProfile: String
    ): Result<List<McpRemoteTool>> {
        val resource = "mcp-server://$server/tools/list"
        val action = "mcp:list_tools:$server"
        val token = authorizeAndConsumeOrFail(
            sessionId, projectId, agentProfile, action, resource, "Listar tools MCP $server"
        ).getOrElse { return Result.failure(it) }

        return try {
            val response = executeSafeWithRetry(server, sessionId, projectId, agentProfile) { transport ->
                transport.sendRpcTracked("tools/list", null) {}
            }
            val tools = response["tools"]?.jsonArray?.mapNotNull { element ->
                val obj = element.jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                McpRemoteTool(
                    serverName = server,
                    toolName = name,
                    description = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty().take(400),
                    inputSchema = obj["inputSchema"]?.jsonObject
                        ?: buildJsonObject { put("type", "object") }
                )
            } ?: emptyList()
            audit(sessionId, action, resource, "MCP_LIST_TOOLS_OK", token.tokenId)
            Result.success(tools)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            audit(sessionId, action, resource, "MCP_LIST_TOOLS_FAILED", token.tokenId)
            Result.failure(IllegalStateException(SafeErrorSanitizer.sanitize(error.message)))
        }
    }

    suspend fun callTool(
        server: String,
        tool: String,
        args: JsonObject,
        requestId: String,
        sessionId: String,
        projectId: String?,
        agentProfile: String
    ): Result<String> {
        require(requestId.isNotBlank()) { "requestId es obligatorio" }
        val key = IdempotencyLedger.computeKey(requestId, server, tool, args, sessionId, projectId)
        val argsHash = StrictAuthorizationGate.sha256(args.toString())
        val resource = "mcp://$server/$tool?argsSha256=$argsHash"
        val action = "mcp:$server:$tool"

        // La autorización se revalida incluso para respuestas cacheadas: una revocación siempre gana.
        val token = authorizeAndConsumeOrFail(
            sessionId, projectId, agentProfile, action, resource, "MCP $server/$tool"
        ).getOrElse { return Result.failure(it) }

        when (val existing = ledger.acquireOrGet(key)) {
            is IdempotencyState.Succeeded -> {
                audit(sessionId, action, resource, "MCP_IDEMPOTENT_REPLAY", token.tokenId)
                return Result.success(existing.resultJson)
            }
            IdempotencyState.TransmittedAmbiguous -> {
                audit(sessionId, action, resource, "MCP_AMBIGUOUS", token.tokenId)
                return Result.failure(McpException.Fatal("Operación ya procesada o estado ambiguo"))
            }
            IdempotencyState.PendingPreSend -> {
                return Result.failure(McpException.Fatal("Operación ya procesada o en curso"))
            }
            null -> Unit
        }

        return try {
            val params = buildJsonObject {
                put("name", tool)
                put("arguments", args)
                putJsonObject("_meta") { put("idempotencyKey", key) }
            }
            val result = executeSafeWithRetry(
                server = server,
                sessionId = sessionId,
                projectId = projectId,
                agentProfile = agentProfile,
                idempotencyKey = key
            ) { transport ->
                transport.sendRpcTracked("tools/call", params) {
                    ledger.markTransmitted(key)
                }
            }
            val output = result.toString().take(256 * 1024)
            ledger.markSucceeded(key, output)
            audit(sessionId, action, resource, "MCP_EXECUTED", token.tokenId)
            Result.success(output)
        } catch (error: CancellationException) {
            ledger.releaseIfPreSend(key)
            throw error
        } catch (error: Exception) {
            // Cualquier fallo antes de transmitir libera la clave; uno ambiguo la conserva.
            ledger.releaseIfPreSend(key)
            audit(sessionId, action, resource, "MCP_FAILED", token.tokenId)
            Result.failure(IllegalStateException(SafeErrorSanitizer.sanitize(error.message)))
        }
    }

    private suspend fun ensureReady(
        server: String,
        sessionId: String,
        projectId: String?,
        agentProfile: String
    ): HardenedMcpTransport {
        transports[server]?.let { existing ->
            if (existing.state.value == McpConnectionState.READY) return existing
        }
        connect(server, sessionId, projectId, agentProfile).getOrThrow()
        return transports[server] ?: throw McpException.Fatal("Transporte no inicializado")
    }

    private suspend fun executeSafeWithRetry(
        server: String,
        sessionId: String,
        projectId: String?,
        agentProfile: String,
        idempotencyKey: String? = null,
        block: suspend (HardenedMcpTransport) -> JsonObject
    ): JsonObject {
        configs[server] ?: throw McpException.Fatal("Servidor no registrado")
        var attempt = 0
        while (true) {
            try {
                val transport = ensureReady(server, sessionId, projectId, agentProfile)
                return block(transport)
            } catch (error: TimeoutCancellationException) {
                if (!canRetry(idempotencyKey, attempt)) {
                    throw retryExhausted(idempotencyKey, "Timeout RPC MCP", error)
                }
                attempt++
                disconnectForRetry(server)
                delay(baseBackoffMs * (1L shl (attempt - 1)))
            } catch (error: McpException) {
                if (!error.isTransient) throw error
                if (!canRetry(idempotencyKey, attempt)) {
                    if (idempotencyKey != null && !ledger.isPreSend(idempotencyKey)) {
                        throw retryExhausted(idempotencyKey, "Fallo RPC MCP", error)
                    }
                    throw error
                }
                attempt++
                disconnectForRetry(server)
                delay(baseBackoffMs * (1L shl (attempt - 1)))
            }
        }
    }

    private suspend fun canRetry(idempotencyKey: String?, attempt: Int): Boolean {
        if (attempt >= maxReconnectRetries) return false
        return idempotencyKey == null || ledger.isPreSend(idempotencyKey)
    }

    private suspend fun retryExhausted(
        idempotencyKey: String?,
        message: String,
        cause: Throwable
    ): McpException = if (idempotencyKey != null && !ledger.isPreSend(idempotencyKey)) {
        McpException.Fatal("Operación ya procesada o estado ambiguo", cause)
    } else {
        McpException.Transient(message, cause)
    }

    private suspend fun disconnectForRetry(server: String) {
        val old = transports.remove(server)
        old?.let { runCatching { it.disconnect() } }
    }

    private suspend fun authorizeAndConsumeOrFail(
        sessionId: String,
        projectId: String?,
        agentProfile: String,
        action: String,
        resource: String,
        preview: String
    ): Result<AuthorizationToken> {
        val hash = StrictAuthorizationGate.sha256(resource)
        val request = AuthorizationRequest(
            sessionId, projectId, agentProfile, action, listOf(resource), hash, preview
        )
        val token = when (val decision = gate.authorize(request)) {
            is AuthorizationDecision.Denied -> {
                audit(sessionId, action, resource, "MCP_DENIED", null)
                if (decision.userDeclined) throw UserDeclinedCancellationException(decision.reason)
                return Result.failure(SecurityException(SafeErrorSanitizer.sanitize(decision.reason)))
            }
            is AuthorizationDecision.Approved -> decision.token
        }
        return gate.verifyAndConsume(token, action, listOf(resource)).fold(
            onSuccess = { Result.success(token) },
            onFailure = { error ->
                audit(sessionId, action, resource, "MCP_TOKEN_REJECTED", token.tokenId)
                Result.failure(SecurityException(SafeErrorSanitizer.sanitize(error.message)))
            }
        )
    }

    private suspend fun audit(
        sessionId: String,
        action: String,
        resource: String,
        decision: String,
        tokenId: String?
    ) {
        auditSink.append(
            AuditRecord(
                id = UUID.randomUUID().toString(),
                sessionId = sessionId,
                action = action,
                canonicalResource = resource,
                resourceHashSha256 = StrictAuthorizationGate.sha256(resource),
                decision = decision,
                tokenId = tokenId,
                timestamp = System.currentTimeMillis()
            )
        )
    }
}

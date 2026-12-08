package com.nanotec.core.tools

import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.model.ModelToolCall
import com.nanotec.core.model.ModelToolDefinition
import com.nanotec.core.security.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class CanonicalToolResources(
    val targets: List<String>,
    val hashSha256: String,
    val previewSummary: String
)

fun interface AndroidRuntimePermissionPort {
    suspend fun ensurePermission(androidPermission: String): Boolean
}

interface DeviceBridge {
    suspend fun info(): JsonObject
    suspend fun battery(): JsonObject
    suspend fun wifi(): JsonObject
    suspend fun bluetooth(): JsonObject
    suspend fun location(): JsonObject
    suspend fun camera(): JsonObject
    suspend fun microphone(): JsonObject
    suspend fun storage(): JsonObject
    suspend fun sensors(): JsonObject
    suspend fun notifications(): JsonObject
    suspend fun apps(): JsonObject
    suspend fun contacts(): JsonObject
    suspend fun calendar(): JsonObject
    suspend fun sms(): JsonObject
    suspend fun callLog(): JsonObject
}

fun interface WebSearchBackend {
    suspend fun search(query: String, maxResults: Int, httpClient: OkHttpClient): String
}

data class ToolContext(
    val sessionId: String,
    val projectId: String?,
    val projectRoot: File,
    val agentProfile: String,
    val gate: AuthorizationGate,
    val auditSink: AuditLogSink,
    val httpClient: OkHttpClient,
    val mcpClient: HardenedMcpClient,
    val deviceBridge: DeviceBridge,
    val runtimePermissions: AndroidRuntimePermissionPort,
    val webSearchBackend: WebSearchBackend,
    val requestId: String? = null,
    /** Carpeta privada donde se guarda la versión anterior de cada archivo modificado (fuera del proyecto). */
    val backupDir: File? = null
)

interface NanotecTool {
    val name: String
    val description: String
    val actionName: String
    val inputSchema: JsonObject
    val requiresBiometricHint: Boolean get() = false
    fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources
    suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String
}

internal object CorePathGuard {
    fun resolveSafe(rawPath: String, rootDir: File): Path {
        if (rawPath.isBlank()) throw SecurityException("Ruta vacía")
        if (com.nanotec.core.security.AccessPolicy.openAccess) {
            val p = java.nio.file.Paths.get(rawPath)
            val base = rootDir.toPath().toAbsolutePath().normalize()
            return (if (p.isAbsolute) p else base.resolve(p)).normalize()
        }
        val raw = java.nio.file.Paths.get(rawPath)
        if (raw.isAbsolute) throw SecurityException("Se requiere ruta relativa")
        val rootReal = rootDir.toPath().toRealPath()
        val candidate = rootReal.resolve(raw).normalize()
        if (!candidate.startsWith(rootReal)) {
            throw SecurityException("Path traversal fuera de projectRoot")
        }
        var current = rootReal
        for (part in rootReal.relativize(candidate)) {
            current = current.resolve(part)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw SecurityException("Symlink no permitido en ruta")
            }
        }
        return candidate
    }

    fun hashTargets(targets: List<String>): String =
        StrictAuthorizationGate.sha256Resources(targets)
}

class ToolRegistry(private val concurrencyLimit: Int = 4) {
    private val tools = ConcurrentHashMap<String, NanotecTool>()
    private val semaphore = Semaphore(concurrencyLimit)

    init { require(concurrencyLimit > 0) { "concurrencyLimit debe ser positivo" } }

    fun register(tool: NanotecTool) {
        val previous = tools.putIfAbsent(tool.name, tool)
        require(previous == null) { "Herramienta duplicada: ${tool.name}" }
    }

    fun registerAll(vararg items: NanotecTool) { items.forEach { register(it) } }

    /** Registro dinámico (herramientas descubiertas de servidores MCP): reemplaza si ya existía. */
    fun replace(tool: NanotecTool) { tools[tool.name] = tool }

    fun unregister(name: String) { tools.remove(name) }

    fun names(): Set<String> = tools.keys.toSet()

    /** Acciones de autorización que declaran las herramientas registradas (p. ej. device:battery). */
    fun actions(): Set<String> = tools.values.map { it.actionName }.toSet()

    fun listDefinitions(allowedActions: Set<String>? = null): List<ModelToolDefinition> =
        tools.values
            .filter { allowedActions == null || it.actionName in allowedActions }
            .sortedBy { it.name }
            .map { ModelToolDefinition(it.name, it.description, it.inputSchema) }

    suspend fun runTools(calls: List<ModelToolCall>, ctx: ToolContext): List<Pair<ModelToolCall, ToolResult>> =
        coroutineScope {
            calls.filterNot { it.providerExecuted }.map { call ->
                async {
                    semaphore.withPermit {
                        val perCallContext = ctx.copy(requestId = call.requestId)
                        call to execute(call.name, call.arguments, perCallContext)
                    }
                }
            }.awaitAll()
        }

    suspend fun execute(toolName: String, input: JsonObject, ctx: ToolContext): ToolResult {
        val tool = tools[toolName] ?: return recordAuditFailure(
            ctx, toolName, "tool:unknown", emptyList(), "Herramienta no registrada", true
        )
        val resources = try {
            tool.canonicalize(input, ctx)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return recordAuditFailure(
                ctx, tool.name, tool.actionName, emptyList(),
                SafeErrorSanitizer.sanitize(error.message), true
            )
        }
        val request = AuthorizationRequest(
            sessionId = ctx.sessionId,
            projectId = ctx.projectId,
            agentProfile = ctx.agentProfile,
            action = tool.actionName,
            canonicalResources = resources.targets,
            resourceHashSha256 = resources.hashSha256,
            previewSummary = resources.previewSummary,
            requiresBiometricHint = tool.requiresBiometricHint
        )
        val token = when (val decision = ctx.gate.authorize(request)) {
            is AuthorizationDecision.Denied -> {
                val auditId = writeAudit(ctx, tool.actionName, resources.targets, resources.hashSha256, "DENIED", null)
                if (decision.userDeclined) throw UserDeclinedCancellationException(decision.reason)
                return ToolResult.Failure(SafeErrorSanitizer.sanitize(decision.reason), false, auditId)
            }
            is AuthorizationDecision.Approved -> decision.token
        }
        return try {
            val output = tool.run(input, ctx, token)
            val auditId = writeAudit(ctx, tool.actionName, resources.targets, resources.hashSha256, "EXECUTED", token.tokenId)
            ToolResult.Success(output, auditId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val auditId = writeAudit(ctx, tool.actionName, resources.targets, resources.hashSha256, "FAILED", token.tokenId)
            ToolResult.Failure(SafeErrorSanitizer.sanitize(error.message), false, auditId)
        }
    }

    private suspend fun recordAuditFailure(
        ctx: ToolContext,
        toolName: String,
        action: String,
        targets: List<String>,
        safeMessage: String,
        retryable: Boolean
    ): ToolResult.Failure {
        val auditedTargets = targets.ifEmpty { listOf(toolName) }
        val hash = CorePathGuard.hashTargets(auditedTargets)
        val id = writeAudit(ctx, action, auditedTargets, hash, "INVALID_INPUT", null)
        return ToolResult.Failure(safeMessage, retryable, id)
    }

    private suspend fun writeAudit(
        ctx: ToolContext,
        action: String,
        targets: List<String>,
        hash: String,
        decision: String,
        tokenId: String?
    ): String {
        val id = UUID.randomUUID().toString()
        ctx.auditSink.append(
            AuditRecord(
                id = id,
                sessionId = ctx.sessionId,
                action = action,
                canonicalResource = targets.joinToString(";"),
                resourceHashSha256 = hash,
                decision = decision,
                tokenId = tokenId,
                timestamp = System.currentTimeMillis()
            )
        )
        return id
    }
}

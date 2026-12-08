package com.nanotec.core.tools

import com.nanotec.core.security.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Request
import java.net.URL

class WebFetchTool : NanotecTool {
    override val name = "web_fetch"
    override val description = "Descarga una URL pública con DNS seguro y autorización por redirect."
    override val actionName = "net:fetch"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") { put("type", "string") }
            putJsonObject("format") { put("type", "string") }
        }
        putJsonArray("required") { add("url") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["url"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta url")
        val parsed = URL(raw)
        validateUrl(parsed)
        val normalized = parsed.toString()
        return CanonicalToolResources(listOf(normalized), CorePathGuard.hashTargets(listOf(normalized)), "Fetch $normalized")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            var current = URL(input["url"]!!.jsonPrimitive.content)
            var currentToken = token
            repeat(6) {
                ctx.gate.verifyAndConsume(currentToken, actionName, listOf(current.toString())).getOrThrow()
                val request = Request.Builder().url(current).get().build()
                ctx.httpClient.newCall(request).execute().use { response ->
                    if (response.code in 300..399) {
                        val location = response.header("Location") ?: throw SecurityException("Redirect sin Location")
                        val next = URL(current, location)
                        validateUrl(next)
                        val target = next.toString()
                        val approval = ctx.gate.authorize(
                            AuthorizationRequest(
                                sessionId = ctx.sessionId,
                                projectId = ctx.projectId,
                                agentProfile = ctx.agentProfile,
                                action = actionName,
                                canonicalResources = listOf(target),
                                resourceHashSha256 = CorePathGuard.hashTargets(listOf(target)),
                                previewSummary = "Redirect a $target"
                            )
                        )
                        currentToken = when (approval) {
                            is AuthorizationDecision.Denied -> {
                                if (approval.userDeclined) throw UserDeclinedCancellationException(approval.reason)
                                throw SecurityException(SafeErrorSanitizer.sanitize(approval.reason))
                            }
                            is AuthorizationDecision.Approved -> approval.token
                        }
                        current = next
                        return@use
                    }
                    if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                    val body = response.body?.source()?.readByteArray(512L * 1024L)?.decodeToString().orEmpty()
                    return@withContext buildJsonObject {
                        put("url", current.toString())
                        put("format", input["format"]?.jsonPrimitive?.contentOrNull ?: "text")
                        put("content", body)
                    }.toString()
                }
            }
            throw SecurityException("Demasiados redirects")
        }

    private fun validateUrl(url: URL) {
        if (url.protocol !in setOf("https", "http")) throw SecurityException("Esquema no permitido")
        if (!url.userInfo.isNullOrEmpty()) throw SecurityException("Credenciales en URL no permitidas")
        if (url.host.isNullOrBlank()) throw SecurityException("URL sin host")
    }
}

class WebSearchTool : NanotecTool {
    override val name = "web_search"
    override val description = "Ejecuta búsqueda web pública mediante backend con DNS seguro."
    override val actionName = "net:search"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("query") { put("type", "string") }
            putJsonObject("max_results") { put("type", "integer") }
        }
        putJsonArray("required") { add("query") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val query = input["query"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Falta query")
        return CanonicalToolResources(listOf("search:$query"), CorePathGuard.hashTargets(listOf("search:$query")), "Search: $query")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String {
        val query = input["query"]!!.jsonPrimitive.content.trim()
        ctx.gate.verifyAndConsume(token, actionName, listOf("search:$query")).getOrThrow()
        val max = (input["max_results"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(1, 10)
        return ctx.webSearchBackend.search(query, max, ctx.httpClient)
    }
}

class McpCallTool : NanotecTool {
    override val name = "mcp_call"
    override val description = "Invoca una herramienta en un servidor MCP registrado."
    override val actionName = "mcp:call"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("server") { put("type", "string") }
            putJsonObject("tool") { put("type", "string") }
            putJsonObject("args") { put("type", "object") }
        }
        putJsonArray("required") { add("server"); add("tool") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val server = input["server"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta server")
        val tool = input["tool"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta tool")
        val args = input["args"]?.jsonObject ?: buildJsonObject {}
        val argsHash = StrictAuthorizationGate.sha256(args.toString())
        val resource = "mcp://$server/$tool?argsSha256=$argsHash"
        return CanonicalToolResources(listOf(resource), CorePathGuard.hashTargets(listOf(resource)), "MCP $server/$tool")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String {
        val server = input["server"]!!.jsonPrimitive.content
        val tool = input["tool"]!!.jsonPrimitive.content
        val args = input["args"]?.jsonObject ?: buildJsonObject {}
        val argsHash = StrictAuthorizationGate.sha256(args.toString())
        val resource = "mcp://$server/$tool?argsSha256=$argsHash"
        ctx.gate.verifyAndConsume(token, actionName, listOf(resource)).getOrThrow()
        return ctx.mcpClient.callTool(
            server = server,
            tool = tool,
            args = args,
            requestId = ctx.requestId ?: throw IllegalArgumentException("Falta requestId para MCP"),
            sessionId = ctx.sessionId,
            projectId = ctx.projectId,
            agentProfile = ctx.agentProfile
        ).getOrThrow().let { McpProxyTool.formatResult(it) }
    }
}


/**
 * Herramienta nativa generada a partir de una herramienta descubierta en un servidor MCP
 * (tools/list). El modelo la ve como `<servidor>_<herramienta>` con el esquema original, igual que
 * OpenCode, y no tiene que conocer el protocolo ni pasar server/tool a mano.
 */
class McpProxyTool(private val remote: com.nanotec.core.mcp.McpRemoteTool) : NanotecTool {
    override val name: String = toolName(remote.serverName, remote.toolName)
    override val description: String =
        "[MCP: ${remote.serverName}] ${remote.description.ifBlank { remote.toolName }}".take(1000)
    override val actionName = "mcp:call"
    override val inputSchema: JsonObject = normalizeSchema(remote.inputSchema)

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val resource = resourceFor(input)
        return CanonicalToolResources(listOf(resource), CorePathGuard.hashTargets(listOf(resource)), "MCP ${remote.serverName}/${remote.toolName}")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String {
        ctx.gate.verifyAndConsume(token, actionName, listOf(resourceFor(input))).getOrThrow()
        val raw = ctx.mcpClient.callTool(
            server = remote.serverName,
            tool = remote.toolName,
            args = input,
            requestId = ctx.requestId ?: throw IllegalArgumentException("Falta requestId para MCP"),
            sessionId = ctx.sessionId,
            projectId = ctx.projectId,
            agentProfile = ctx.agentProfile
        ).getOrThrow()
        return formatResult(raw)
    }

    private fun resourceFor(input: JsonObject) =
        "mcp://${remote.serverName}/${remote.toolName}?argsSha256=${StrictAuthorizationGate.sha256(input.toString())}"

    companion object {
        fun toolName(server: String, tool: String): String =
            "${server}_$tool".replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)

        /** Los proveedores exigen type=object con properties; algunos servidores MCP las omiten. */
        fun normalizeSchema(schema: JsonObject): JsonObject = buildJsonObject {
            schema.forEach { (k, v) -> put(k, v) }
            if (!schema.containsKey("type")) put("type", "object")
            if (!schema.containsKey("properties")) putJsonObject("properties") {}
        }

        /** Convierte el resultado MCP ({content:[{type:text,text}], isError}) en texto para el modelo. */
        fun formatResult(raw: String): String {
            val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return raw
            val content = obj["content"] as? JsonArray ?: return raw
            val text = content.joinToString("\n") { part ->
                val p = part as? JsonObject ?: return@joinToString part.toString()
                when (p["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> p["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    "image" -> "[imagen ${p["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()} omitida]"
                    "resource" -> (p["resource"] as? JsonObject)?.let {
                        it["text"]?.jsonPrimitive?.contentOrNull ?: it["uri"]?.jsonPrimitive?.contentOrNull
                    }.orEmpty()
                    else -> p.toString()
                }
            }.ifBlank { raw }
            if (obj["isError"]?.jsonPrimitive?.booleanOrNull == true) throw IllegalStateException(text.take(2000))
            return text
        }
    }
}

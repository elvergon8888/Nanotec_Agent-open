package com.nanotec.core.model.providers

import com.nanotec.core.model.*
import com.nanotec.core.model.transport.ApiKeyResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.IOException

private val jsonMedia = "application/json".toMediaType()
private val parser = Json { ignoreUnknownKeys = true }

private fun Request.Builder.jsonBody(body: JsonObject, apiKey: String?): Request.Builder {
    header("Content-Type", "application/json")
    if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey")
    return post(body.toString().toRequestBody(jsonMedia))
}

private suspend fun ResponseBody.consumeLines(block: suspend (String) -> Unit) {
    source().use { source ->
        while (true) {
            val line = source.readUtf8Line() ?: break
            block(line)
        }
    }
}

/** Error HTTP con un extracto del cuerpo (sin cabeceras) para poder diagnosticar 401/404/429. */
private fun httpFailure(name: String, response: okhttp3.Response): IOException {
    val detail = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
        .replace(Regex("\\s+"), " ").take(300)
    return IOException("$name HTTP ${response.code}" + if (detail.isNotBlank()) ": $detail" else "")
}

/** La API de Anthropic vive en /v1/messages; la base "https://api.anthropic.com" daba 404. */
private fun anthropicBase(raw: String): String =
    raw.trim().trimEnd('/').let { if (it.endsWith("/v1")) it else "$it/v1" }

/** Gemini rechaza $schema, additionalProperties y similares que sí traen los esquemas MCP. */
private fun cleanGeminiSchema(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> buildJsonObject {
        element.forEach { (k, v) ->
            if (k != "\$schema" && k != "additionalProperties" && k != "\$id" && k != "\$ref" && k != "definitions" && k != "\$defs") {
                put(k, cleanGeminiSchema(v))
            }
        }
    }
    is JsonArray -> buildJsonArray { element.forEach { add(cleanGeminiSchema(it)) } }
    else -> element
}

/** El catálogo entrega ".../v1beta"; el cliente añade la ruta completa, así que se normaliza la base. */
private fun googleBase(raw: String): String =
    raw.trim().trimEnd('/').removeSuffix("/v1beta").removeSuffix("/v1")

private fun newCallId(): String = "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)

private fun String.asData(): String? =
    if (startsWith("data:")) substringAfter(':').trim() else null

private fun JsonObject.usageOpenAi(): TokenUsage? = this["usage"]?.jsonObject?.let {
    TokenUsage(
        inputTokens = it["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        outputTokens = it["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        cacheReadTokens = it["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
        cacheWriteTokens = it["prompt_cache_miss_tokens"]?.jsonPrimitive?.intOrNull ?: 0
    )
}

private fun finishOpenAi(reason: String?): FinishReason = when (reason) {
    "stop" -> FinishReason.STOP
    "tool_calls" -> FinishReason.TOOL_CALLS
    "length" -> FinishReason.LENGTH
    "content_filter" -> FinishReason.CONTENT_FILTER
    else -> FinishReason.ERROR
}

private fun openAiMessages(request: ModelRequest): JsonArray = buildJsonArray {
    request.messages.forEach { message ->
        add(buildJsonObject {
            when (message) {
                is ChatMessage.System -> { put("role", "system"); put("content", message.text) }
                is ChatMessage.User -> {
                    put("role", "user")
                    val (plain, images) = ImageAttachments.split(message.text)
                    val encoded = images.mapNotNull { r -> ImageAttachments.base64(r)?.let { r.mime to it } }
                    if (encoded.isEmpty()) put("content", plain) else putJsonArray("content") {
                        add(buildJsonObject { put("type", "text"); put("text", plain.ifBlank { "(imagen adjunta)" }) })
                        encoded.forEach { (mime, b64) ->
                            add(buildJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") { put("url", "data:$mime;base64,$b64") }
                            })
                        }
                    }
                }
                is ChatMessage.Assistant -> {
                    put("role", "assistant")
                    if (message.text != null) put("content", message.text)
                    if (message.toolCalls.isNotEmpty()) {
                        putJsonArray("tool_calls") {
                            message.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    put("id", call.id)
                                    put("type", "function")
                                    putJsonObject("function") {
                                        put("name", call.name)
                                        put("arguments", call.arguments.toString())
                                    }
                                })
                            }
                        }
                    }
                }
                is ChatMessage.ToolResult -> {
                    put("role", "tool")
                    put("tool_call_id", message.toolCallId)
                    put("content", message.content)
                }
            }
        })
    }
}

private data class ToolAccumulator(
    var id: String,
    var name: String,
    val arguments: StringBuilder = StringBuilder()
)

private fun toolFromAccumulator(call: ToolAccumulator): ModelToolCall {
    val args = runCatching { parser.parseToJsonElement(call.arguments.toString()).jsonObject }
        .getOrDefault(buildJsonObject {})
    return ModelToolCall(call.id.ifBlank { newCallId() }, call.name, args)
}

class OpenAiCompatibleModelClient(
    private val http: OkHttpClient,
    private val apiKeys: ApiKeyResolver
) : ModelClient {
    override val providerKind = ProviderKind.OPENAI_COMPATIBLE

    override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
        val key = apiKeys.resolveKey(providerKind, request.model.apiKeyRef)
        val body = buildJsonObject {
            put("model", request.model.modelId)
            put("stream", true)
            if (request.model.baseUrl.contains("api.openai.com")) {
                putJsonObject("stream_options") { put("include_usage", true) }
            }
            put("messages", openAiMessages(request))
            put("max_tokens", request.generation.maxOutputTokens)
            request.generation.temperature?.let { put("temperature", it) }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    request.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.inputSchema)
                            }
                        })
                    }
                }
            }
        }
        val url = request.model.baseUrl.trim().trimEnd('/').removeSuffix("/chat/completions") + "/chat/completions"
        val httpRequest = Request.Builder().url(url).jsonBody(body, key).build()
        val response = withContext(Dispatchers.IO) { http.newCall(httpRequest).execute() }
        response.use {
            if (!response.isSuccessful) throw httpFailure("OpenAI-compatible", response)
            var usage: TokenUsage? = null
            var finish = FinishReason.STOP
            val tools = linkedMapOf<Int, ToolAccumulator>()
            val body = response.body ?: throw IOException("Respuesta OpenAI vacía")
            body.consumeLines { line ->
                val data = line.asData() ?: return@consumeLines
                if (data == "[DONE]") return@consumeLines
                val event = parser.parseToJsonElement(data).jsonObject
                event["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.let { choice ->
                    val delta = choice["delta"]?.jsonObject ?: choice["message"]?.jsonObject
                    delta?.get("content")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                        emit(ModelStreamEvent.TextDelta(it))
                    }
                    delta?.get("tool_calls")?.jsonArray?.forEach { element ->
                        val obj = element.jsonObject
                        val index = obj["index"]?.jsonPrimitive?.intOrNull ?: 0
                        val function = obj["function"]?.jsonObject
                        val current = tools[index] ?: ToolAccumulator("", "")
                        obj["id"]?.jsonPrimitive?.contentOrNull?.let { current.id = it }
                        function?.get("name")?.jsonPrimitive?.contentOrNull?.let { current.name = it }
                        function?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { current.arguments.append(it) }
                        tools[index] = current
                    }
                    choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { finish = finishOpenAi(it) }
                }
                event.usageOpenAi()?.let { usage = it }
            }
            tools.values.forEach { emit(ModelStreamEvent.ToolCallReady(toolFromAccumulator(it))) }
            emit(ModelStreamEvent.Finished(finish, usage))
        }
    }.flowOn(Dispatchers.IO)
}

/**
 * Anthropic exige que cada tool_result vaya precedido por el tool_use correspondiente en el turno
 * del asistente, y que los resultados consecutivos viajen en un único mensaje de usuario.
 * La versión anterior descartaba los tool_use y la API respondía 400 en el segundo paso.
 */
private fun anthropicMessages(request: ModelRequest): JsonArray = buildJsonArray {
    val pendingResults = mutableListOf<JsonObject>()
    fun flushResults(target: JsonArrayBuilder) {
        if (pendingResults.isEmpty()) return
        target.add(buildJsonObject {
            put("role", "user")
            putJsonArray("content") { pendingResults.forEach { add(it) } }
        })
        pendingResults.clear()
    }
    request.messages.filterNot { it is ChatMessage.System }.forEach { message ->
        if (message !is ChatMessage.ToolResult) flushResults(this)
        when (message) {
            is ChatMessage.User -> add(buildJsonObject {
                put("role", "user")
                val (plain, images) = ImageAttachments.split(message.text)
                val encoded = images.mapNotNull { r -> ImageAttachments.base64(r)?.let { r.mime to it } }
                if (encoded.isEmpty()) put("content", plain) else putJsonArray("content") {
                    encoded.forEach { (mime, b64) ->
                        add(buildJsonObject {
                            put("type", "image")
                            putJsonObject("source") { put("type", "base64"); put("media_type", mime); put("data", b64) }
                        })
                    }
                    add(buildJsonObject { put("type", "text"); put("text", plain.ifBlank { "(imagen adjunta)" }) })
                }
            })
            is ChatMessage.Assistant -> add(buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") {
                    if (!message.text.isNullOrEmpty()) add(buildJsonObject {
                        put("type", "text"); put("text", message.text)
                    })
                    message.toolCalls.forEach { call ->
                        add(buildJsonObject {
                            put("type", "tool_use")
                            put("id", call.id)
                            put("name", call.name)
                            put("input", call.arguments)
                        })
                    }
                    if (message.text.isNullOrEmpty() && message.toolCalls.isEmpty()) add(buildJsonObject {
                        put("type", "text"); put("text", "...")
                    })
                }
            })
            is ChatMessage.ToolResult -> pendingResults.add(buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", message.toolCallId)
                put("content", message.content)
                put("is_error", message.isError)
            })
            is ChatMessage.System -> Unit
        }
    }
    flushResults(this)
}

class AnthropicModelClient(
    private val http: OkHttpClient,
    private val apiKeys: ApiKeyResolver
) : ModelClient {
    override val providerKind = ProviderKind.ANTHROPIC

    override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
        val body = buildJsonObject {
            put("model", request.model.modelId)
            put("max_tokens", request.generation.maxOutputTokens)
            put("stream", true)
            request.generation.temperature?.let { put("temperature", it) }
            val system = request.messages.filterIsInstance<ChatMessage.System>().joinToString("\n") { it.text }
            if (system.isNotBlank()) put("system", system)
            put("messages", anthropicMessages(request))
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    request.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.inputSchema)
                        })
                    }
                }
            }
        }
        val key = apiKeys.resolveKey(providerKind, request.model.apiKeyRef)
        val requestBuilder = Request.Builder()
            .url(anthropicBase(request.model.baseUrl) + "/messages")
            .header("x-api-key", key.orEmpty())
            .header("anthropic-version", "2023-06-01")
            .jsonBody(body, null)
        val response = withContext(Dispatchers.IO) { http.newCall(requestBuilder.build()).execute() }
        response.use {
            if (!response.isSuccessful) throw httpFailure("Anthropic", response)
            val tools = linkedMapOf<Int, ToolAccumulator>()
            var usage: TokenUsage? = null
            var finish = FinishReason.STOP
            val body = response.body ?: throw IOException("Respuesta Anthropic vacía")
            body.consumeLines { line ->
                val data = line.asData() ?: return@consumeLines
                val event = parser.parseToJsonElement(data).jsonObject
                when (event["type"]?.jsonPrimitive?.contentOrNull) {
                    "content_block_start" -> {
                        val block = event["content_block"]?.jsonObject
                        if (block?.get("type")?.jsonPrimitive?.contentOrNull == "tool_use") {
                            val index = event["index"]?.jsonPrimitive?.intOrNull ?: 0
                            tools[index] = ToolAccumulator(
                                block["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                block["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            )
                        }
                    }
                    "content_block_delta" -> {
                        val delta = event["delta"]?.jsonObject
                        when (delta?.get("type")?.jsonPrimitive?.contentOrNull) {
                            "text_delta" -> delta["text"]?.jsonPrimitive?.contentOrNull?.let {
                                emit(ModelStreamEvent.TextDelta(it))
                            }
                            "input_json_delta" -> {
                                val index = event["index"]?.jsonPrimitive?.intOrNull ?: 0
                                tools[index]?.arguments?.append(delta["partial_json"]?.jsonPrimitive?.contentOrNull.orEmpty())
                            }
                        }
                    }
                    "message_start" -> event["message"]?.jsonObject?.get("usage")?.jsonObject?.let {
                        usage = TokenUsage(it["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0, 0)
                    }
                    "message_delta" -> {
                        when (event["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.contentOrNull) {
                            "end_turn" -> finish = FinishReason.STOP
                            "max_tokens" -> finish = FinishReason.LENGTH
                            "tool_use" -> finish = FinishReason.TOOL_CALLS
                        }
                        event["usage"]?.jsonObject?.let {
                            val previous = usage?.inputTokens ?: 0
                            usage = TokenUsage(previous, it["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0)
                        }
                    }
                }
            }
            tools.values.forEach { emit(ModelStreamEvent.ToolCallReady(toolFromAccumulator(it))) }
            emit(ModelStreamEvent.Finished(finish, usage))
        }
    }.flowOn(Dispatchers.IO)
}

class GoogleGeminiModelClient(
    private val http: OkHttpClient,
    private val apiKeys: ApiKeyResolver
) : ModelClient {
    override val providerKind = ProviderKind.GOOGLE

    override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
        val key = apiKeys.resolveKey(providerKind, request.model.apiKeyRef)
        val system = request.messages.filterIsInstance<ChatMessage.System>().joinToString("\n") { it.text }
        val body = buildJsonObject {
            if (system.isNotBlank()) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") { add(buildJsonObject { put("text", system) }) }
                }
            }
            putJsonArray("contents") {
                request.messages.filterNot { it is ChatMessage.System }.forEach { message ->
                    add(buildJsonObject {
                        put("role", if (message is ChatMessage.Assistant) "model" else "user")
                        putJsonArray("parts") {
                            when (message) {
                                is ChatMessage.User -> {
                                    val (plain, images) = ImageAttachments.split(message.text)
                                    images.forEach { r ->
                                        ImageAttachments.base64(r)?.let { b64 ->
                                            add(buildJsonObject {
                                                putJsonObject("inlineData") { put("mimeType", r.mime); put("data", b64) }
                                            })
                                        }
                                    }
                                    add(buildJsonObject { put("text", plain.ifBlank { "(imagen adjunta)" }) })
                                }
                                is ChatMessage.Assistant -> {
                                    if (!message.text.isNullOrEmpty()) add(buildJsonObject { put("text", message.text) })
                                    message.toolCalls.forEach { call ->
                                        add(buildJsonObject {
                                            putJsonObject("functionCall") {
                                                put("name", call.name)
                                                put("args", call.arguments)
                                            }
                                        })
                                    }
                                    if (message.text.isNullOrEmpty() && message.toolCalls.isEmpty()) {
                                        add(buildJsonObject { put("text", "...") })
                                    }
                                }
                                is ChatMessage.ToolResult -> add(buildJsonObject {
                                    putJsonObject("functionResponse") {
                                        put("name", message.toolName)
                                        putJsonObject("response") {
                                            put(if (message.isError) "error" else "result", message.content)
                                        }
                                    }
                                })
                                is ChatMessage.System -> Unit
                            }
                        }
                    })
                }
            }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    add(buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            request.tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", cleanGeminiSchema(tool.inputSchema))
                                })
                            }
                        }
                    })
                }
            }
            putJsonObject("generationConfig") {
                put("maxOutputTokens", request.generation.maxOutputTokens)
                request.generation.temperature?.let { put("temperature", it) }
            }
        }
        val requestBuilder = Request.Builder()
            .url(googleBase(request.model.baseUrl) + "/v1beta/models/" + request.model.modelId + ":streamGenerateContent?alt=sse")
            .header("x-goog-api-key", key.orEmpty())
            .jsonBody(body, null)
        val response = withContext(Dispatchers.IO) { http.newCall(requestBuilder.build()).execute() }
        response.use {
            if (!response.isSuccessful) throw httpFailure("Google", response)
            var usage: TokenUsage? = null
            var finish = FinishReason.STOP
            var sawToolCall = false
            val body = response.body ?: throw IOException("Respuesta Google vacía")
            body.consumeLines { line ->
                val data = line.asData() ?: return@consumeLines
                val event = parser.parseToJsonElement(data).jsonObject
                event["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.let { candidate ->
                    candidate["content"]?.jsonObject?.get("parts")?.jsonArray?.forEach { part ->
                        val obj = part.jsonObject
                        obj["text"]?.jsonPrimitive?.contentOrNull?.let { emit(ModelStreamEvent.TextDelta(it)) }
                        obj["functionCall"]?.jsonObject?.let { call ->
                            sawToolCall = true
                            emit(ModelStreamEvent.ToolCallReady(ModelToolCall(
                                id = newCallId(),
                                name = call["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                arguments = call["args"]?.jsonObject ?: buildJsonObject {}
                            )))
                        }
                    }
                    when (candidate["finishReason"]?.jsonPrimitive?.contentOrNull) {
                        "STOP" -> finish = FinishReason.STOP
                        "MAX_TOKENS" -> finish = FinishReason.LENGTH
                        "SAFETY" -> finish = FinishReason.CONTENT_FILTER
                    }
                }
                event["usageMetadata"]?.jsonObject?.let {
                    usage = TokenUsage(
                        it["promptTokenCount"]?.jsonPrimitive?.intOrNull ?: 0,
                        it["candidatesTokenCount"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }
            }
            if (sawToolCall) finish = FinishReason.TOOL_CALLS
            emit(ModelStreamEvent.Finished(finish, usage))
        }
    }.flowOn(Dispatchers.IO)
}

class OllamaLocalModelClient(private val http: OkHttpClient) : ModelClient {
    override val providerKind = ProviderKind.LOCAL_OLLAMA

    override fun stream(request: ModelRequest): Flow<ModelStreamEvent> = flow {
        val body = buildJsonObject {
            put("model", request.model.modelId)
            put("stream", true)
            put("messages", ollamaMessages(request))
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    request.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.inputSchema)
                            }
                        })
                    }
                }
            }
        }
        val response = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(request.model.baseUrl.trimEnd('/') + "/api/chat").jsonBody(body, null).build()).execute()
        }
        response.use {
            if (!response.isSuccessful) throw httpFailure("Ollama", response)
            var usage: TokenUsage? = null
            var sawTool = false
            val body = response.body ?: throw IOException("Respuesta Ollama vacía")
            body.consumeLines { line ->
                if (line.isBlank()) return@consumeLines
                val event = parser.parseToJsonElement(line).jsonObject
                event["message"]?.jsonObject?.let { message ->
                    message["content"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                        emit(ModelStreamEvent.TextDelta(it))
                    }
                    message["tool_calls"]?.jsonArray?.forEach { element ->
                        val obj = element.jsonObject
                        val function = obj["function"]?.jsonObject
                        sawTool = true
                        emit(ModelStreamEvent.ToolCallReady(ModelToolCall(
                            id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: newCallId(),
                            name = function?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
                            arguments = function?.get("arguments")?.jsonObject ?: buildJsonObject {}
                        )))
                    }
                }
                if (event["done"]?.jsonPrimitive?.booleanOrNull == true) {
                    usage = TokenUsage(
                        event["prompt_eval_count"]?.jsonPrimitive?.intOrNull ?: 0,
                        event["eval_count"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }
            }
            emit(ModelStreamEvent.Finished(if (sawTool) FinishReason.TOOL_CALLS else FinishReason.STOP, usage))
        }
    }.flowOn(Dispatchers.IO)
}

/** Ollama espera `arguments` como objeto JSON (no como string) y mensajes `tool` con `tool_name`. */
private fun ollamaMessages(request: ModelRequest): JsonArray = buildJsonArray {
    request.messages.forEach { message ->
        add(buildJsonObject {
            when (message) {
                is ChatMessage.System -> { put("role", "system"); put("content", message.text) }
                is ChatMessage.User -> {
                    put("role", "user")
                    val (plain, images) = ImageAttachments.split(message.text)
                    put("content", plain)
                    val encoded = images.mapNotNull { r -> ImageAttachments.base64(r) }
                    if (encoded.isNotEmpty()) putJsonArray("images") { encoded.forEach { add(it) } }
                }
                is ChatMessage.Assistant -> {
                    put("role", "assistant")
                    put("content", message.text.orEmpty())
                    if (message.toolCalls.isNotEmpty()) {
                        putJsonArray("tool_calls") {
                            message.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    putJsonObject("function") {
                                        put("name", call.name)
                                        put("arguments", call.arguments)
                                    }
                                })
                            }
                        }
                    }
                }
                is ChatMessage.ToolResult -> {
                    put("role", "tool")
                    put("tool_name", message.toolName)
                    put("content", message.content)
                }
            }
        })
    }
}

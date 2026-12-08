package com.nanotec.core.mcp

import com.nanotec.core.security.SafeErrorSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Correlación JSON-RPC con limpieza garantizada en timeout, cancelación y fallo de envío. */
class SafeJsonRpcCorrelation {
    private val sequence = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()

    fun pendingCount(): Int = pending.size

    fun allocate(method: String, params: JsonObject? = null): Pair<Long, String> {
        val id = sequence.getAndIncrement()
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            if (params != null) put("params", params)
        }
        return id to payload.toString()
    }

    fun register(id: Long): CompletableDeferred<JsonObject> {
        val deferred = CompletableDeferred<JsonObject>()
        check(pending.putIfAbsent(id, deferred) == null) { "ID JSON-RPC duplicado" }
        return deferred
    }

    fun removePending(id: Long) { pending.remove(id) }

    fun complete(raw: String, json: Json) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val id = obj["id"]?.jsonPrimitive?.longOrNull ?: return
        val deferred = pending.remove(id) ?: return
        val error = obj["error"]?.jsonObject
        if (error != null) {
            val code = error["code"]?.jsonPrimitive?.intOrNull ?: -32000
            val message = SafeErrorSanitizer.sanitize(error["message"]?.jsonPrimitive?.contentOrNull)
            val exception = if (code == -32000 || code == -32603) {
                McpException.Transient(message)
            } else {
                McpException.Fatal(message)
            }
            deferred.completeExceptionally(exception)
        } else {
            deferred.complete(obj["result"]?.jsonObject ?: buildJsonObject {})
        }
    }

    fun failAll(error: Throwable) {
        pending.keys.toList().forEach { id ->
            pending.remove(id)?.completeExceptionally(error)
        }
    }

    suspend fun awaitWithCleanup(
        id: Long,
        timeoutMs: Long,
        sendBlock: suspend () -> Unit
    ): JsonObject {
        val deferred = register(id)
        return try {
            withTimeout(timeoutMs) {
                sendBlock()
                deferred.await()
            }
        } finally {
            removePending(id)
            if (!deferred.isCompleted) deferred.cancel()
        }
    }
}

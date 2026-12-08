package com.nanotec.core.agent.hardening

import com.nanotec.core.agent.SessionMemoryPort
import com.nanotec.core.model.ChatMessage
import com.nanotec.core.model.ModelToolCall
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object ProviderExecutedRecorder {
    suspend fun recordProviderExecutedOutcome(
        memory: SessionMemoryPort,
        sessionId: String,
        call: ModelToolCall,
        providerResultJson: String?
    ) {
        val payload = if (!providerResultJson.isNullOrBlank()) {
            providerResultJson
        } else {
            buildJsonObject {
                put("status", "resultUnavailable")
                put("tool", call.name)
                put("callId", call.id)
            }.toString()
        }
        memory.appendMessage(
            sessionId,
            ChatMessage.ToolResult(call.id, call.name, payload, isError = false),
            tokenEstimate = (payload.length / 4).coerceAtLeast(1)
        )
    }
}

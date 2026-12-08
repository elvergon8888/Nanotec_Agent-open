package com.nanotec.core.memory.adapters

import androidx.room.withTransaction
import com.nanotec.core.agent.SessionMemoryPort
import com.nanotec.core.memory.db.*
import com.nanotec.core.model.*
import com.nanotec.core.security.*
import kotlinx.serialization.json.*
import java.util.UUID

class RoomRuleStore(private val dao: NanotecDao) : RuleStore {
    override suspend fun currentRevision(): Long = dao.currentPolicyRevision()

    override suspend fun findActiveRulesForAction(action: String, nowMs: Long): List<StoredPermissionRule> =
        dao.findActiveRulesForAction(action, nowMs).map {
            StoredPermissionRule(
                it.id,
                RuleScope.valueOf(it.scope),
                it.scopeId,
                it.action,
                it.resourcePattern,
                PolicyEffect.valueOf(it.policy),
                it.createdAt,
                it.expiresAt
            )
        }

    override suspend fun upsertRule(rule: StoredPermissionRule) {
        dao.upsertRuleAndRevision(
            PermissionRuleEntity(
                rule.id,
                rule.scope.name,
                rule.scopeId,
                rule.action,
                rule.resourcePattern,
                rule.policy.name,
                rule.createdAt,
                rule.expiresAt
            )
        )
    }

    override suspend fun deleteRule(ruleId: String) = dao.deleteRuleAndRevision(ruleId)
}

class RoomAuditLogSink(private val dao: NanotecDao) : AuditLogSink {
    override suspend fun append(record: AuditRecord) {
        dao.appendAudit(
            AuditLogEntity(
                record.id,
                record.sessionId,
                record.action,
                record.canonicalResource,
                record.resourceHashSha256,
                record.decision,
                record.tokenId,
                record.timestamp
            )
        )
    }
}

class RoomSessionMemoryAdapter(private val db: NanotecDatabase) : SessionMemoryPort {
    private val dao = db.dao()

    override suspend fun getContextWindowLimit(sessionId: String): Int = 200_000

    override suspend fun loadActiveMessages(sessionId: String): List<ChatMessage> {
        val session = dao.getSession(sessionId)
        val output = mutableListOf<ChatMessage>()
        if (!session?.summaryText.isNullOrBlank()) {
            output.add(ChatMessage.System("Resumen de contexto previo:\n" + session!!.summaryText))
        }
        output.addAll(dao.getActiveMessages(sessionId).map { it.toChatMessage() })
        return output
    }

    override suspend fun appendMessage(sessionId: String, message: ChatMessage, tokenEstimate: Int): String {
        ensureSession(sessionId)
        val id = UUID.randomUUID().toString()
        db.withTransaction {
            val order = dao.getMaxMessageOrder(sessionId) + 1
            dao.insertMessage(message.toEntity(id, sessionId, order, tokenEstimate.coerceAtLeast(1)))
            dao.touchSession(sessionId, System.currentTimeMillis())
        }
        return id
    }

    override suspend fun applyCompaction(sessionId: String, compactedCount: Int, summaryText: String) {
        if (compactedCount <= 0) return
        db.withTransaction {
            val active = dao.getActiveMessages(sessionId)
            val maxOrder = active.take(compactedCount).lastOrNull()?.orderIndex ?: return@withTransaction
            dao.markMessagesCompacted(sessionId, maxOrder)
            val current = ensureSession(sessionId)
            dao.upsertSession(current.copy(summaryText = summaryText, summaryUpToMessageOrder = maxOrder, updatedAt = System.currentTimeMillis()))
        }
    }

    override suspend fun recordUsage(sessionId: String, step: Int, usage: TokenUsage) {
        val session = ensureSession(sessionId)
        dao.insertUsage(
            UsageEventEntity(
                sessionId = sessionId,
                stepIndex = step,
                provider = "unknown",
                model = session.modelId,
                inputTokens = usage.inputTokens,
                outputTokens = usage.outputTokens,
                cacheReadTokens = usage.cacheReadTokens,
                cacheWriteTokens = usage.cacheWriteTokens,
                reasoningTokens = usage.reasoningTokens,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    override suspend fun listPendingInputs(sessionId: String): List<String> =
        dao.getPendingInputs(sessionId).map { it.inputText }

    override suspend fun markInputDrained(sessionId: String, inputText: String) {
        dao.deletePendingInput(sessionId, inputText)
    }

    private suspend fun ensureSession(sessionId: String): SessionEntity {
        val existing = dao.getSession(sessionId)
        if (existing != null) return existing
        val now = System.currentTimeMillis()
        val created = SessionEntity(
            id = sessionId,
            title = "Sesión $sessionId",
            status = "IDLE",
            agentProfile = "build",
            modelId = "claude-sonnet",
            summaryText = null,
            summaryUpToMessageOrder = 0,
            createdAt = now,
            updatedAt = now
        )
        dao.upsertSession(created)
        return created
    }

    private fun MessageEntity.toChatMessage(): ChatMessage = when (role) {
        "SYSTEM" -> ChatMessage.System(content)
        "USER" -> ChatMessage.User(content)
        "ASSISTANT" -> ChatMessage.Assistant(content.ifEmpty { null }, decodeToolCalls(toolCallsJson))
        "TOOL" -> ChatMessage.ToolResult(toolCallId.orEmpty(), toolName.orEmpty(), content, isError)
        else -> ChatMessage.System(content)
    }

    private fun ChatMessage.toEntity(id: String, sessionId: String, order: Int, estimate: Int): MessageEntity {
        val now = System.currentTimeMillis()
        return when (this) {
            is ChatMessage.System -> MessageEntity(id, sessionId, order, "SYSTEM", text, null, null, null, false, estimate, false, now)
            is ChatMessage.User -> MessageEntity(id, sessionId, order, "USER", text, null, null, null, false, estimate, false, now)
            is ChatMessage.Assistant -> MessageEntity(id, sessionId, order, "ASSISTANT", text.orEmpty(), null, null, encodeToolCalls(toolCalls), false, estimate, false, now)
            is ChatMessage.ToolResult -> MessageEntity(id, sessionId, order, "TOOL", content, toolCallId, toolName, null, isError, estimate, false, now)
        }
    }

    private fun encodeToolCalls(calls: List<ModelToolCall>): String = buildJsonArray {
        calls.forEach { call ->
            add(buildJsonObject {
                put("id", call.id)
                put("name", call.name)
                put("arguments", call.arguments)
                put("providerExecuted", call.providerExecuted)
                put("requestId", call.requestId)
            })
        }
    }.toString()

    private fun decodeToolCalls(raw: String?): List<ModelToolCall> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            Json.parseToJsonElement(raw).jsonArray.map { element ->
                val obj = element.jsonObject
                ModelToolCall(
                    id = obj["id"]!!.jsonPrimitive.content,
                    name = obj["name"]!!.jsonPrimitive.content,
                    arguments = obj["arguments"]?.jsonObject ?: buildJsonObject {},
                    providerExecuted = obj["providerExecuted"]?.jsonPrimitive?.booleanOrNull ?: false,
                    requestId = obj["requestId"]?.jsonPrimitive?.contentOrNull ?: obj["id"]!!.jsonPrimitive.content
                )
            }
        }.getOrDefault(emptyList())
    }
}

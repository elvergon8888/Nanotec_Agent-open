package com.nanotec.core.memory.db

import androidx.room.*

@Entity(tableName = "permission_rules")
data class PermissionRuleEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val scopeId: String?,
    val action: String,
    val resourcePattern: String,
    val policy: String,
    val createdAt: Long,
    val expiresAt: Long?
)

@Entity(tableName = "policy_revisions")
data class PolicyRevisionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "audit_log")
data class AuditLogEntity(
    @PrimaryKey val id: String,
    val sessionId: String?,
    val action: String,
    val canonicalResource: String,
    val resourceHashSha256: String,
    val decision: String,
    val tokenId: String?,
    val timestamp: Long
)

data class SessionMessageCount(val sessionId: String, val total: Int)

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val status: String,
    val agentProfile: String,
    val modelId: String,
    val summaryText: String?,
    val summaryUpToMessageOrder: Int,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "messages",
    indices = [Index(value = ["sessionId", "orderIndex"], unique = true), Index(value = ["sessionId", "isCompacted"])]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val orderIndex: Int,
    val role: String,
    val content: String,
    val toolCallId: String?,
    val toolName: String?,
    val toolCallsJson: String?,
    val isError: Boolean,
    val tokenCountEstimate: Int,
    val isCompacted: Boolean,
    val createdAt: Long
)

@Entity(tableName = "usage_events")
data class UsageEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val stepIndex: Int,
    val provider: String,
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheReadTokens: Int,
    val cacheWriteTokens: Int,
    val reasoningTokens: Int,
    val createdAt: Long
)

@Entity(tableName = "pending_inputs")
data class PendingInputEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val inputText: String,
    val createdAt: Long
)

@Dao
interface NanotecDao {
    @Query("SELECT * FROM permission_rules WHERE action = :action AND (expiresAt IS NULL OR expiresAt > :nowMs)")
    suspend fun findActiveRulesForAction(action: String, nowMs: Long): List<PermissionRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPermissionRule(rule: PermissionRuleEntity)

    @Query("DELETE FROM permission_rules WHERE id = :ruleId")
    suspend fun deletePermissionRule(ruleId: String)

    @Insert
    suspend fun insertPolicyRevision(revision: PolicyRevisionEntity)

    @Query("SELECT COALESCE(MAX(id), 1) FROM policy_revisions")
    suspend fun currentPolicyRevision(): Long

    @Transaction
    suspend fun upsertRuleAndRevision(rule: PermissionRuleEntity) {
        upsertPermissionRule(rule)
        insertPolicyRevision(PolicyRevisionEntity())
    }

    @Transaction
    suspend fun deleteRuleAndRevision(ruleId: String) {
        deletePermissionRule(ruleId)
        insertPolicyRevision(PolicyRevisionEntity())
    }

    @Insert
    suspend fun appendAudit(entry: AuditLogEntity)

    @Query("SELECT * FROM audit_log WHERE (:action IS NULL OR action = :action) ORDER BY timestamp DESC")
    fun observeAudit(action: String?): kotlinx.coroutines.flow.Flow<List<AuditLogEntity>>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getSession(sessionId: String): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    fun observeSessions(): kotlinx.coroutines.flow.Flow<List<SessionEntity>>

    @Query("SELECT sessionId AS sessionId, COUNT(*) AS total FROM messages GROUP BY sessionId")
    fun observeMessageCounts(): kotlinx.coroutines.flow.Flow<List<SessionMessageCount>>

    @Query("UPDATE sessions SET updatedAt = :now WHERE id = :sessionId")
    suspend fun touchSession(sessionId: String, now: Long)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteMessagesOf(sessionId: String)

    @Query("DELETE FROM usage_events WHERE sessionId = :sessionId")
    suspend fun deleteUsageOf(sessionId: String)

    @Query("DELETE FROM pending_inputs WHERE sessionId = :sessionId")
    suspend fun deletePendingOf(sessionId: String)

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSessionRow(sessionId: String)

    @Query("SELECT COALESCE(MAX(orderIndex), 0) FROM messages WHERE sessionId = :sessionId")
    suspend fun getMaxMessageOrder(sessionId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: MessageEntity)

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId AND isCompacted = 0 ORDER BY orderIndex ASC")
    suspend fun getActiveMessages(sessionId: String): List<MessageEntity>

    @Query("UPDATE messages SET isCompacted = 1 WHERE sessionId = :sessionId AND orderIndex <= :maxOrder")
    suspend fun markMessagesCompacted(sessionId: String, maxOrder: Int)

    @Insert
    suspend fun insertUsage(event: UsageEventEntity)

    @Query("SELECT COALESCE(SUM(tokenCountEstimate), 0) FROM messages WHERE sessionId = :sessionId AND isCompacted = 0")
    suspend fun contextTokens(sessionId: String): Int

    @Query("SELECT COALESCE(SUM(inputTokens), 0) FROM usage_events WHERE sessionId = :sessionId")
    suspend fun totalInputTokens(sessionId: String): Int

    @Query("SELECT COALESCE(SUM(outputTokens), 0) FROM usage_events WHERE sessionId = :sessionId")
    suspend fun totalOutputTokens(sessionId: String): Int

    @Query("SELECT decision FROM audit_log WHERE decision IN ('FAILED', 'DENIED') ORDER BY timestamp DESC LIMIT 1")
    suspend fun latestErrorDecision(): String?

    @Query("SELECT * FROM pending_inputs WHERE sessionId = :sessionId ORDER BY id ASC")
    suspend fun getPendingInputs(sessionId: String): List<PendingInputEntity>

    @Insert
    suspend fun insertPendingInput(input: PendingInputEntity)

    @Query("DELETE FROM pending_inputs WHERE sessionId = :sessionId AND inputText = :inputText")
    suspend fun deletePendingInput(sessionId: String, inputText: String)
}

@Database(
    entities = [
        PermissionRuleEntity::class,
        PolicyRevisionEntity::class,
        AuditLogEntity::class,
        SessionEntity::class,
        MessageEntity::class,
        UsageEventEntity::class,
        PendingInputEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class NanotecDatabase : RoomDatabase() {
    abstract fun dao(): NanotecDao
}

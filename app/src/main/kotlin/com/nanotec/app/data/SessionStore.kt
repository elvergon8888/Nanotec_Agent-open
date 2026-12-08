package com.nanotec.app.data

import com.nanotec.app.domain.SettingsRepository
import com.nanotec.app.viewmodel.SessionSummaryUi
import com.nanotec.core.agent.SessionMemoryPort
import com.nanotec.core.memory.db.NanotecDao
import com.nanotec.core.memory.db.SessionEntity
import com.nanotec.core.model.ChatMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine

/** Sesiones y historial persistentes (Room). Antes la lista vivía solo en memoria y se perdía. */
interface SessionStore {
    fun observe(): Flow<List<SessionSummaryUi>>
    suspend fun create(id: String, title: String)
    suspend fun delete(id: String)
    suspend fun history(id: String): List<ChatMessage>
    suspend fun autoTitle(id: String, firstMessage: String)
    suspend fun lastSessionId(): String
    suspend fun rememberLast(id: String)
}

class RoomSessionStore(
    private val dao: NanotecDao,
    private val memory: SessionMemoryPort,
    private val settings: SettingsRepository
) : SessionStore {

    override fun observe(): Flow<List<SessionSummaryUi>> =
        combine(dao.observeSessions(), dao.observeMessageCounts()) { list, counts ->
            val byId = counts.associate { it.sessionId to it.total }
            list.map { SessionSummaryUi(it.id, it.title, it.status, it.updatedAt, byId[it.id] ?: 0) }
        }

    override suspend fun create(id: String, title: String) {
        val now = System.currentTimeMillis()
        dao.upsertSession(
            SessionEntity(id, title, "IDLE", "build", "claude-sonnet", null, 0, now, now)
        )
    }

    override suspend fun delete(id: String) {
        dao.deleteMessagesOf(id)
        dao.deleteUsageOf(id)
        dao.deletePendingOf(id)
        dao.deleteSessionRow(id)
    }

    override suspend fun history(id: String): List<ChatMessage> = memory.loadActiveMessages(id)

    override suspend fun autoTitle(id: String, firstMessage: String) {
        val title = firstMessage.lineSequence().firstOrNull().orEmpty().trim().take(40).ifBlank { return }
        val existing = dao.getSession(id)
        if (existing == null) {
            create(id, title)
        } else if (existing.title.startsWith("Sesión ") || existing.title == "Nueva sesión") {
            dao.upsertSession(existing.copy(title = title))
        }
    }

    override suspend fun lastSessionId(): String = settings.settings.first().lastSessionId

    override suspend fun rememberLast(id: String) = settings.updateLastSession(id)
}

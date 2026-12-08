package com.nanotec.app.data

import com.nanotec.app.domain.*
import com.nanotec.core.memory.db.NanotecDao
import com.nanotec.core.model.ProviderKind
import com.nanotec.core.security.AuditRecord
import com.nanotec.core.tools.ToolRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class AppAgentStatusRepository(
    private val settings: SettingsRepository,
    private val dao: NanotecDao,
    private val sessionId: String = "default"
) : AgentStatusRepository {
    override fun observeStatus(): Flow<AgentStatusSnapshot> = settings.settings.map { current ->
        val session = dao.getSession(sessionId)
        AgentStatusSnapshot(
            engineState = session?.status ?: "IDLE",
            activeModelId = current.activeModelId,
            activeProvider = providerFor(current.activeModelId),
            contextUsedTokens = dao.contextTokens(sessionId),
            contextWindowTokens = 200_000,
            totalInputTokens = dao.totalInputTokens(sessionId),
            totalOutputTokens = dao.totalOutputTokens(sessionId),
            lastSafeError = dao.latestErrorDecision()
        )
    }

    private fun providerFor(modelId: String): ProviderKind = when {
        modelId.startsWith("claude") -> ProviderKind.ANTHROPIC
        modelId.startsWith("gpt") -> ProviderKind.OPENAI_COMPATIBLE
        modelId.startsWith("gemini") -> ProviderKind.GOOGLE
        else -> ProviderKind.LOCAL_OLLAMA
    }
}

class AppToolsCatalogRepository(private val registry: ToolRegistry) : ToolsCatalogRepository {
    override fun observeTools(): Flow<List<ToolDescriptorUi>> = flowOf(
        registry.listDefinitions().map { definition ->
            val action = when (definition.name) {
                "read_file", "glob", "grep", "list_dir" -> "fs:read"
                "write_file", "edit_file" -> "fs:write"
                "shell" -> "shell:exec"
                "git_status", "git_diff", "git_log" -> "git:read"
                "git_commit", "git_init" -> "git:write"
                "todowrite" -> "todo:write"
                "web_fetch" -> "net:fetch"
                "web_search" -> "net:search"
                "mcp_call" -> "mcp:call"
                else -> "device:*"
            }
            ToolDescriptorUi(
                name = definition.name,
                actionName = action,
                description = definition.description,
                isRestricted = action.startsWith("shell:") || action.startsWith("mcp:") || action == "fs:write"
            )
        }
    )
}

class AppExecutionTraceRepository(private val dao: NanotecDao) : ExecutionTraceRepository {
    override fun observeTrace(filterAction: String?): Flow<List<AuditRecord>> =
        dao.observeAudit(filterAction).map { entries ->
            entries.map {
                AuditRecord(
                    it.id,
                    it.sessionId,
                    it.action,
                    it.canonicalResource,
                    it.resourceHashSha256,
                    it.decision,
                    it.tokenId,
                    it.timestamp
                )
            }
        }
}

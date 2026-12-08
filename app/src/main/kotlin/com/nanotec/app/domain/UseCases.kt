package com.nanotec.app.domain

import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.model.ProviderKind
import com.nanotec.core.security.*
import kotlinx.coroutines.flow.Flow

data class AgentStatusSnapshot(
    val engineState: String,
    val activeModelId: String,
    val activeProvider: ProviderKind,
    val contextUsedTokens: Int,
    val contextWindowTokens: Int,
    val totalInputTokens: Int,
    val totalOutputTokens: Int,
    val lastSafeError: String?
)

data class MemoryEntryUi(
    val id: String,
    val scope: String,
    val title: String,
    val content: String,
    val updatedAt: Long
)

data class ToolDescriptorUi(
    val name: String,
    val actionName: String,
    val description: String,
    val isRestricted: Boolean
)

data class ProviderConfigUi(
    val id: String,
    val provider: ProviderKind,
    val modelId: String,
    val baseUrl: String,
    val temperature: Double?,
    val maxOutputTokens: Int,
    val isSelected: Boolean
)

data class SkillUi(
    val id: String,
    val name: String,
    val description: String,
    val sourceUri: String,
    val enabled: Boolean,
    val configJson: String
)

data class UserSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val language: String = "es",
    val activeModelId: String = "claude-sonnet",
    /** Ruta absoluta de la carpeta de proyecto elegida; null = carpeta interna de la app. */
    val projectRoot: String? = null,
    val lastSessionId: String = "default"
)

interface SettingsRepository {
    val settings: Flow<UserSettings>
    suspend fun updateTheme(mode: ThemeMode)
    suspend fun updateLanguage(language: String)
    suspend fun updateActiveModel(modelId: String)
    suspend fun updateProjectRoot(path: String?) {}
    suspend fun updateLastSession(sessionId: String) {}
}

interface MemoryKnowledgeRepository {
    fun observeEntries(query: String): Flow<List<MemoryEntryUi>>
    suspend fun upsertEntry(entry: MemoryEntryUi)
    suspend fun deleteEntry(id: String)
}

interface ExecutionTraceRepository {
    fun observeTrace(filterAction: String?): Flow<List<AuditRecord>>
}

interface ProviderConfigRepository {
    fun observeProviders(): Flow<List<ProviderConfigUi>>
    suspend fun upsertProvider(config: ProviderConfigUi, apiKey: String?)
    suspend fun selectModel(providerId: String)
    suspend fun deleteProvider(providerId: String) {}
}

interface SkillRepository {
    fun observeSkills(): Flow<List<SkillUi>>
    suspend fun installOrUpdate(skill: SkillUi)
    suspend fun setEnabled(skillId: String, enabled: Boolean)
    suspend fun uninstall(skillId: String)
}

interface AgentStatusRepository {
    fun observeStatus(): Flow<AgentStatusSnapshot>
}

interface ToolsCatalogRepository {
    fun observeTools(): Flow<List<ToolDescriptorUi>>
}

class ObserveAgentStatusUseCase(private val repo: AgentStatusRepository) {
    operator fun invoke(): Flow<AgentStatusSnapshot> = repo.observeStatus()
}

class ManageMemoryUseCase(
    private val repo: MemoryKnowledgeRepository,
    private val gate: AuthorizationGate,
    private val audit: AuditLogSink
) {
    fun observe(query: String): Flow<List<MemoryEntryUi>> = repo.observeEntries(query)

    suspend fun save(entry: MemoryEntryUi, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "memory:write", "memory://${entry.scope}/${entry.id}", "Guardar memoria ${entry.title}") {
            repo.upsertEntry(entry)
        }

    suspend fun delete(id: String, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "memory:delete", "memory://$id", "Eliminar memoria $id") {
            repo.deleteEntry(id)
        }
}

class ManageToolsPermissionsUseCase(
    private val catalog: ToolsCatalogRepository,
    private val ruleStore: RuleStore,
    private val gate: AuthorizationGate,
    private val audit: AuditLogSink
) {
    fun observeTools(): Flow<List<ToolDescriptorUi>> = catalog.observeTools()
    suspend fun listRules(action: String): List<StoredPermissionRule> =
        ruleStore.findActiveRulesForAction(action, System.currentTimeMillis())

    suspend fun upsertRule(rule: StoredPermissionRule, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "policy:write", "policy://${rule.scope}/${rule.action}", "Actualizar regla ${rule.action}", requiresBiometric = true) {
            ruleStore.upsertRule(rule)
        }

    suspend fun deleteRule(ruleId: String, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "policy:delete", "policy://$ruleId", "Eliminar regla $ruleId", requiresBiometric = true) {
            ruleStore.deleteRule(ruleId)
        }
}

class ObserveExecutionTraceUseCase(private val repo: ExecutionTraceRepository) {
    operator fun invoke(filterAction: String? = null): Flow<List<AuditRecord>> = repo.observeTrace(filterAction)
}

class ManageProvidersUseCase(
    private val repo: ProviderConfigRepository,
    private val settings: SettingsRepository,
    private val gate: AuthorizationGate,
    private val audit: AuditLogSink
) {
    fun observeProviders(): Flow<List<ProviderConfigUi>> = repo.observeProviders()

    suspend fun saveProvider(cfg: ProviderConfigUi, apiKey: String?, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "provider:write", "provider://${cfg.provider}/${cfg.modelId}", "Configurar ${cfg.modelId}") {
            repo.upsertProvider(cfg, apiKey)
        }

    suspend fun deleteProvider(providerId: String, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "provider:delete", "provider://$providerId", "Eliminar proveedor") {
            repo.deleteProvider(providerId)
        }

    suspend fun selectModel(providerId: String, modelId: String, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "provider:select", "provider://$providerId/$modelId", "Seleccionar modelo $modelId") {
            repo.selectModel(providerId)
            settings.updateActiveModel(modelId)
        }
}

class ManageSkillsUseCase(
    private val repo: SkillRepository,
    private val gate: AuthorizationGate,
    private val audit: AuditLogSink
) {
    fun observeSkills(): Flow<List<SkillUi>> = repo.observeSkills()

    suspend fun installOrConfigure(skill: SkillUi, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "skill:install", "skill://${skill.name}", "Instalar/configurar skill ${skill.name}") {
            repo.installOrUpdate(skill)
        }

    suspend fun toggle(skillId: String, enabled: Boolean, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "skill:toggle", "skill://$skillId", "Cambiar estado skill") {
            repo.setEnabled(skillId, enabled)
        }

    suspend fun uninstall(skillId: String, sessionId: String): Result<Unit> =
        guardedAction(gate, audit, sessionId, "skill:uninstall", "skill://$skillId", "Desinstalar skill $skillId") {
            repo.uninstall(skillId)
        }
}

internal suspend fun guardedAction(
    gate: AuthorizationGate,
    audit: AuditLogSink,
    sessionId: String,
    action: String,
    resource: String,
    preview: String,
    requiresBiometric: Boolean = false,
    block: suspend () -> Unit
): Result<Unit> {
    val hash = StrictAuthorizationGate.sha256(resource)
    val req = AuthorizationRequest(sessionId, null, "ui", action, listOf(resource), hash, preview, requiresBiometric)
    val token = when (val dec = gate.authorize(req)) {
        is AuthorizationDecision.Denied -> {
            audit.append(AuditRecord(java.util.UUID.randomUUID().toString(), sessionId, action, resource, hash, "DENIED", null, System.currentTimeMillis()))
            return Result.failure(SecurityException(SafeErrorSanitizer.sanitize(dec.reason)))
        }
        is AuthorizationDecision.Approved -> dec.token
    }
    return gate.verifyAndConsume(token, action, listOf(resource)).fold(
        onSuccess = {
            block()
            audit.append(AuditRecord(java.util.UUID.randomUUID().toString(), sessionId, action, resource, hash, "EXECUTED", token.tokenId, System.currentTimeMillis()))
            Result.success(Unit)
        },
        onFailure = { err ->
            audit.append(AuditRecord(java.util.UUID.randomUUID().toString(), sessionId, action, resource, hash, "TOKEN_REJECTED", token.tokenId, System.currentTimeMillis()))
            Result.failure(SecurityException(SafeErrorSanitizer.sanitize(err.message)))
        }
    )
}

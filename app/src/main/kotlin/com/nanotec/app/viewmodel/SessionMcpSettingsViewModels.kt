package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.data.SessionStore
import com.nanotec.app.security.authorizeUiAction
import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.agent.SessionExecutionCoordinator
import com.nanotec.core.mcp.McpRemoteTool
import com.nanotec.core.mcp.McpServerConfig
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.security.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.UUID

data class SessionSummaryUi(
    val id: String,
    val title: String,
    val status: String,
    val lastActivityMs: Long,
    val messageCount: Int = 0
)

class SessionViewModel(
    private val coordinator: SessionExecutionCoordinator,
    private val gate: AuthorizationGate,
    private val auditSink: AuditLogSink,
    /** Si se indica, la lista de sesiones es persistente (Room) y sobrevive al reinicio. */
    private val store: SessionStore? = null
) : ViewModel() {

    private val _sessions = MutableStateFlow<List<SessionSummaryUi>>(emptyList())
    val sessions: StateFlow<List<SessionSummaryUi>> = _sessions.asStateFlow()

    init {
        if (store != null) {
            viewModelScope.launch { store.observe().collect { list -> _sessions.value = list } }
        }
    }

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun createSession(title: String) {
        viewModelScope.launch {
            val id = UUID.randomUUID().toString()
            val auth = authorizeUiAction(gate, auditSink, id, "session:create", "session://$id", "Crear sesión $title")
            if (auth.isFailure) {
                _error.value = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)
                return@launch
            }
            val finalTitle = title.ifBlank { "Nueva sesión" }
            if (store != null) store.create(id, finalTitle)
            else _sessions.update { it + SessionSummaryUi(id, finalTitle, "IDLE", System.currentTimeMillis()) }
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, sessionId, "session:delete", "session://$sessionId", "Eliminar sesión $sessionId")
            if (auth.isFailure) {
                _error.value = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)
                return@launch
            }
            coordinator.interrupt(sessionId)
            if (store != null) store.delete(sessionId)
            else _sessions.update { list -> list.filterNot { it.id == sessionId } }
        }
    }

    fun resumeSession(sessionId: String, modelId: String) {
        coordinator.resume(sessionId, null, null, "build", modelId)
    }
}

data class McpServerUiItem(
    val config: McpServerConfig,
    val connected: Boolean = false,
    val tools: List<McpRemoteTool> = emptyList()
)

class McpViewModel(
    private val mcpClient: HardenedMcpClient,
    private val gate: AuthorizationGate,
    private val auditSink: AuditLogSink
) : ViewModel() {

    private val _servers = MutableStateFlow<List<McpServerUiItem>>(emptyList())
    val servers: StateFlow<List<McpServerUiItem>> = _servers.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun addOrUpdateServer(config: McpServerConfig) {
        viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, "ui", "mcp:config:write", "mcp-server://${config.name}", "Guardar servidor MCP ${config.name}")
            if (auth.isFailure) {
                _error.value = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)
                return@launch
            }
            mcpClient.registerServer(config)
            _servers.update { list -> list.filterNot { it.config.name == config.name } + McpServerUiItem(config) }
        }
    }

    fun removeServer(name: String) {
        viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, "ui", "mcp:config:delete", "mcp-server://$name", "Eliminar servidor MCP $name")
            if (auth.isFailure) {
                _error.value = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)
                return@launch
            }
            _servers.update { list -> list.filterNot { it.config.name == name } }
        }
    }

    fun connectAndDiscover(name: String, sessionId: String = "ui") {
        viewModelScope.launch {
            val res = mcpClient.connect(name, sessionId, null, "ui")
            if (res.isFailure) {
                _error.value = SafeErrorSanitizer.sanitize(res.exceptionOrNull()?.message)
                return@launch
            }
            val tools = mcpClient.listTools(name, sessionId, null, "ui").getOrDefault(emptyList())
            _servers.update { list ->
                list.map { if (it.config.name == name) it.copy(connected = true, tools = tools) else it }
            }
        }
    }

    fun disconnect(name: String) {
        _servers.update { list ->
            list.map { if (it.config.name == name) it.copy(connected = false, tools = emptyList()) else it }
        }
    }
}

data class SettingsUiState(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val language: String = "es",
    val androidPermissions: Map<String, Boolean> = emptyMap(),
    val activeRules: List<StoredPermissionRule> = emptyList(),
    val errorBanner: String? = null
)

class SettingsViewModel(
    private val ruleStore: RuleStore,
    private val gate: AuthorizationGate,
    private val auditSink: AuditLogSink
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    fun setTheme(mode: ThemeMode) {
        viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, "ui", "settings:write", "settings://theme/${mode.name}", "Cambiar tema")
            if (auth.isSuccess) _state.update { it.copy(themeMode = mode, errorBanner = null) }
            else _state.update { it.copy(errorBanner = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)) }
        }
    }

    fun setLanguage(lang: String) {
        viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, "ui", "settings:write", "settings://language/$lang", "Cambiar idioma")
            if (auth.isSuccess) _state.update { it.copy(language = lang, errorBanner = null) }
            else _state.update { it.copy(errorBanner = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)) }
        }
    }

    fun refreshRulesForAction(action: String) {
        viewModelScope.launch {
            val rules = ruleStore.findActiveRulesForAction(action, System.currentTimeMillis())
            _state.update { it.copy(activeRules = rules) }
        }
    }

    fun upsertSecurityRule(rule: StoredPermissionRule) {
        viewModelScope.launch {
            val auth = authorizeUiAction(
                gate, auditSink, "ui", "policy:write",
                "policy://${rule.scope}/${rule.action}/${rule.resourcePattern}",
                "Modificar política ${rule.action}", requiresBiometric = true
            )
            if (auth.isFailure) {
                _state.update { it.copy(errorBanner = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)) }
                return@launch
            }
            ruleStore.upsertRule(rule)
            refreshRulesForAction(rule.action)
        }
    }
}

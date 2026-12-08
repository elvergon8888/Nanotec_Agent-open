package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.domain.*
import com.nanotec.core.security.AuditRecord
import com.nanotec.core.security.SafeErrorSanitizer
import com.nanotec.core.security.StoredPermissionRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class AgentStatusViewModel(observeStatus: ObserveAgentStatusUseCase) : ViewModel() {
    val status: StateFlow<AgentStatusSnapshot?> = observeStatus()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryViewModel(private val useCase: ManageMemoryUseCase) : ViewModel() {
    private val _query = MutableStateFlow("")
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val entries: StateFlow<List<MemoryEntryUi>> = _query
        .flatMapLatest { useCase.observe(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun search(query: String) { _query.value = query }

    fun saveEntry(entry: MemoryEntryUi, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.save(entry, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun deleteEntry(id: String, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.delete(id, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }
}

class ToolsPermissionsViewModel(private val useCase: ManageToolsPermissionsUseCase) : ViewModel() {
    val tools: StateFlow<List<ToolDescriptorUi>> = useCase.observeTools()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _rules = MutableStateFlow<List<StoredPermissionRule>>(emptyList())
    val rules: StateFlow<List<StoredPermissionRule>> = _rules.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun loadRulesFor(action: String) {
        viewModelScope.launch { _rules.value = useCase.listRules(action) }
    }

    fun saveRule(rule: StoredPermissionRule, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.upsertRule(rule, sessionId)
                .onSuccess { loadRulesFor(rule.action) }
                .onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun removeRule(ruleId: String, action: String, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.deleteRule(ruleId, sessionId)
                .onSuccess { loadRulesFor(action) }
                .onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ExecutionTraceViewModel(private val useCase: ObserveExecutionTraceUseCase) : ViewModel() {
    private val _actionFilter = MutableStateFlow<String?>(null)
    val trace: StateFlow<List<AuditRecord>> = _actionFilter
        .flatMapLatest { useCase(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setFilter(action: String?) { _actionFilter.value = action?.takeIf { it.isNotBlank() } }
}

class ProvidersViewModel(private val useCase: ManageProvidersUseCase) : ViewModel() {
    val providers: StateFlow<List<ProviderConfigUi>> = useCase.observeProviders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun saveProvider(cfg: ProviderConfigUi, apiKey: String?, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.saveProvider(cfg, apiKey, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun deleteProvider(providerId: String, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.deleteProvider(providerId, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun selectModel(providerId: String, modelId: String, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.selectModel(providerId, modelId, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }
}

class SkillsViewModel(private val useCase: ManageSkillsUseCase) : ViewModel() {
    val skills: StateFlow<List<SkillUi>> = useCase.observeSkills()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun installOrConfigure(skill: SkillUi, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.installOrConfigure(skill, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun toggle(skillId: String, enabled: Boolean, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.toggle(skillId, enabled, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun uninstall(skillId: String, sessionId: String = "ui") {
        viewModelScope.launch {
            useCase.uninstall(skillId, sessionId).onFailure { _error.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }
}

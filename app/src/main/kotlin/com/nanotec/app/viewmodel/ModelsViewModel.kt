package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.data.CatalogModel
import com.nanotec.app.data.CatalogProvider
import com.nanotec.app.data.ModelCatalog
import com.nanotec.app.data.ProviderKeyStore
import com.nanotec.app.domain.ProviderConfigRepository
import com.nanotec.app.domain.ProviderConfigUi
import com.nanotec.app.domain.SettingsRepository
import com.nanotec.app.domain.guardedAction
import com.nanotec.core.security.AuditLogSink
import com.nanotec.core.security.AuthorizationGate
import com.nanotec.core.security.SafeErrorSanitizer
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class ActiveModelInfo(
    val providerId: String,
    val providerName: String,
    val modelName: String,
    val vision: Boolean,
    val free: Boolean,
    val contextTokens: Int = 0
)

/** Pantalla de modelos al estilo OpenCode: eliges proveedor, pegas la API key y escoges modelo. */
class ModelsViewModel(
    private val catalog: ModelCatalog,
    private val keys: ProviderKeyStore,
    private val repo: ProviderConfigRepository,
    private val settings: SettingsRepository,
    private val gate: AuthorizationGate,
    private val audit: AuditLogSink,
    private val tester: com.nanotec.app.data.ProviderTester? = null
) : ViewModel() {

    val providers: StateFlow<List<CatalogProvider>> = catalog.providers
    val catalogStatus: StateFlow<String> = catalog.status
    val connected: StateFlow<Set<String>> = keys.connected

    /** Id activo: "proveedor::modelo". */
    val activeId: StateFlow<String> = settings.settings.map { it.activeModelId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Modelo activo resuelto contra el catálogo (nombre legible y si admite imágenes). */
    val activeModel: StateFlow<ActiveModelInfo?> = combine(settings.settings.map { it.activeModelId }, catalog.providers) { id, provs ->
        val providerId = id.substringBefore("::", "")
        val modelId = id.substringAfter("::", "")
        if (providerId.isEmpty()) null else {
            val p = provs.firstOrNull { it.id == providerId }
            val m = p?.models?.firstOrNull { it.id == modelId }
            if (p != null && m != null) ActiveModelInfo(p.id, p.name, m.name, m.vision, m.free, m.contextTokens) else null
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** Claves enmascaradas y resultado de "Probar" por proveedor conectado (para la pestaña de claves). */
    private val _masks = MutableStateFlow<Map<String, String>>(emptyMap())
    val masks: StateFlow<Map<String, String>> = _masks.asStateFlow()
    private val _tests = MutableStateFlow<Map<String, TestUi>>(emptyMap())
    val tests: StateFlow<Map<String, TestUi>> = _tests.asStateFlow()

    data class TestUi(val running: Boolean, val ok: Boolean? = null, val latencyMs: Long = 0, val message: String = "")

    init {
        viewModelScope.launch { catalog.ensureLoaded(); catalog.refreshIfStale() }
        viewModelScope.launch { keys.connected.collect { ids -> refreshMasks(ids) } }
    }

    private suspend fun refreshMasks(ids: Set<String>) {
        _masks.value = ids.mapNotNull { id -> keys.masked(id)?.let { id to it } }.toMap()
    }

    fun test(provider: CatalogProvider) {
        val t = tester ?: return
        viewModelScope.launch {
            _tests.update { it + (provider.id to TestUi(running = true)) }
            val result = t.test(provider, keys.get(provider.id))
            _tests.update { it + (provider.id to TestUi(false, result.ok, result.latencyMs, result.message)) }
        }
    }

    fun refreshCatalog() {
        viewModelScope.launch { catalog.refreshIfStale(force = true) }
    }

    fun connect(provider: CatalogProvider, apiKey: String) {
        val clean = apiKey.trim()
        if (clean.isEmpty()) { _message.value = "Pega tu API key."; return }
        viewModelScope.launch {
            runCatching { keys.save(provider.id, clean) }
                .onSuccess { _message.value = "${provider.name} conectado. Elige un modelo." }
                .onFailure { _message.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun disconnect(provider: CatalogProvider) {
        viewModelScope.launch { keys.remove(provider.id); _message.value = "${provider.name} desconectado." }
    }

    fun select(provider: CatalogProvider, model: CatalogModel, sessionId: String = "ui") {
        viewModelScope.launch {
            val configId = configId(provider.id, model.id)
            val cfg = ProviderConfigUi(
                id = configId,
                provider = model.kind,
                modelId = model.id,
                baseUrl = model.baseUrl,
                temperature = null,
                maxOutputTokens = model.maxOutputTokens.coerceIn(4_096, 32_768),
                isSelected = true
            )
            guardedAction(gate, audit, sessionId, "provider:select", "provider://${provider.id}/${model.id}", "Usar ${model.name}") {
                repo.upsertProvider(cfg, null)
                repo.selectModel(configId)
                settings.updateActiveModel(configId)
            }.onSuccess { _message.value = "Modelo activo: ${model.name} (${provider.name})" }
                .onFailure { _message.value = SafeErrorSanitizer.sanitize(it.message) }
        }
    }

    fun dismissMessage() { _message.value = null }

    companion object {
        fun configId(providerId: String, modelId: String) = "$providerId::$modelId"
    }
}

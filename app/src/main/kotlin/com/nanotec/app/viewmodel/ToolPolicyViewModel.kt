package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.data.ToolGroup
import com.nanotec.app.data.ToolPolicyManager
import com.nanotec.core.security.PolicyEffect
import com.nanotec.core.security.SafeErrorSanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ToolPolicyViewModel(private val manager: ToolPolicyManager) : ViewModel() {
    val groups: List<ToolGroup> get() = manager.groups

    private val _effects = MutableStateFlow<Map<String, PolicyEffect>>(emptyMap())
    val effects: StateFlow<Map<String, PolicyEffect>> = _effects.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _effects.value = manager.groups.associate { it.id to manager.effectOf(it) }
        }
    }

    fun set(group: ToolGroup, effect: PolicyEffect) {
        viewModelScope.launch {
            try {
                manager.apply(group, effect)
                _effects.update { it + (group.id to effect) }
                _error.value = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // El cambio NO quedó aplicado: la UI sigue mostrando la política anterior.
                _error.value = "No se pudo guardar la política de '${group.title}': ${SafeErrorSanitizer.sanitize(e.message)}"
            }
        }
    }

    fun dismissError() { _error.value = null }
}

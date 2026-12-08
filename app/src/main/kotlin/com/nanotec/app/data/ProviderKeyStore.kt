package com.nanotec.app.data

import android.content.SharedPreferences
import com.nanotec.core.memory.vault.SecretVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Una API key por proveedor del catálogo (no por modelo), guardada cifrada en el SecretVault.
 * La lista de proveedores conectados (solo ids, nada secreto) vive en SharedPreferences.
 */
class ProviderKeyStore(
    private val vault: SecretVault,
    private val prefs: SharedPreferences
) {
    private val _connected = MutableStateFlow(prefs.getStringSet(KEY_SET, emptySet()).orEmpty().toSet())
    val connected: StateFlow<Set<String>> = _connected.asStateFlow()

    suspend fun save(catalogProviderId: String, apiKey: String) {
        vault.putProviderApiKey(vaultKey(catalogProviderId), apiKey.trim())
        update(_connected.value + catalogProviderId)
    }

    suspend fun remove(catalogProviderId: String) {
        runCatching { vault.deleteProviderApiKey(vaultKey(catalogProviderId)) }
        update(_connected.value - catalogProviderId)
    }

    suspend fun get(catalogProviderId: String): String? =
        try { vault.getProviderApiKey(vaultKey(catalogProviderId)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** Clave enmascarada para mostrarla en pantalla: `sk-ant-••••••••9f2A`. */
    suspend fun masked(catalogProviderId: String): String? {
        val key = get(catalogProviderId) ?: return null
        if (key.length <= 10) return "••••••••"
        return key.take(6) + "••••••••" + key.takeLast(4)
    }

    private fun update(set: Set<String>) {
        prefs.edit().putStringSet(KEY_SET, set).apply()
        _connected.value = set
    }

    companion object {
        private const val KEY_SET = "connected_providers"
        fun vaultKey(catalogProviderId: String) = "cat:$catalogProviderId"
    }
}

package com.nanotec.app.data

import com.nanotec.app.data.local.ExtendedDataDao
import com.nanotec.core.model.ModelClient
import com.nanotec.core.model.ModelDescriptor
import com.nanotec.core.model.ProviderKind
import com.nanotec.core.model.ProviderRegistry

/**
 * Registro de modelos que une los modelos por defecto con los que el usuario configura en la
 * pantalla "Modelos" (NVIDIA NIM, OpenRouter, Ollama, etc.). Antes el registro era un mapa fijo y
 * esa pantalla no tenía ningún efecto sobre el agente.
 */
class DynamicProviderRegistry(
    clients: List<ModelClient>,
    private val defaults: Map<String, ModelDescriptor>,
    private val dao: ExtendedDataDao,
    private val catalog: ModelCatalog? = null
) : ProviderRegistry {
    private val clientsByKind = clients.associateBy { it.providerKind }

    override fun clientFor(provider: ProviderKind): ModelClient =
        clientsByKind[provider] ?: throw IllegalArgumentException("Proveedor no registrado: $provider")

    override suspend fun resolveModel(modelId: String): ModelDescriptor {
        val configs = dao.listProvidersOnce()
        // El id activo es "proveedorCatalogo::modelo"; también se acepta un id de modelo suelto.
        val match = configs.firstOrNull { it.id == modelId } ?: configs.filter { it.modelId == modelId }.let { list ->
            list.firstOrNull { it.isSelected } ?: list.firstOrNull()
        }
        if (match != null) {
            val catalogProviderId = match.id.substringBefore("::", missingDelimiterValue = "")
            catalog?.ensureLoaded()
            val fromCatalog = if (catalogProviderId.isNotEmpty()) catalog?.find(catalogProviderId, match.modelId) else null
            val kind = runCatching { ProviderKind.valueOf(match.provider) }.getOrDefault(ProviderKind.OPENAI_COMPATIBLE)
            return ModelDescriptor(
                provider = kind,
                modelId = match.modelId,
                baseUrl = match.baseUrl.trim().ifBlank { defaultBaseUrl(kind) },
                contextWindowTokens = (fromCatalog?.contextTokens ?: 0).takeIf { it >= 8_192 } ?: 128_000,
                defaultMaxOutputTokens = match.maxOutputTokens.coerceAtLeast(256),
                supportsToolCalling = true,
                supportsPromptCaching = false,
                apiKeyRef = if (catalogProviderId.isNotEmpty()) ProviderKeyStore.vaultKey(catalogProviderId) else match.id
            )
        }
        return defaults[modelId]
            ?: throw IllegalArgumentException("Modelo no configurado. Ve a Modelos, agrega uno y pulsa Usar.")
    }

    private fun defaultBaseUrl(kind: ProviderKind) = when (kind) {
        ProviderKind.ANTHROPIC -> "https://api.anthropic.com/v1"
        ProviderKind.GOOGLE -> "https://generativelanguage.googleapis.com"
        ProviderKind.LOCAL_OLLAMA -> "http://127.0.0.1:11434"
        ProviderKind.OPENAI_COMPATIBLE -> "https://api.openai.com/v1"
    }
}

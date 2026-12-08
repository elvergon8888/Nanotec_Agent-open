package com.nanotec.core.model.providers

import com.nanotec.core.model.*

class DefaultProviderRegistry(
    clients: List<ModelClient>,
    private val models: Map<String, ModelDescriptor>
) : ProviderRegistry {
    private val clientsByKind = clients.associateBy { it.providerKind }

    override fun clientFor(provider: ProviderKind): ModelClient =
        clientsByKind[provider] ?: throw IllegalArgumentException("Proveedor no registrado: $provider")

    override suspend fun resolveModel(modelId: String): ModelDescriptor =
        models[modelId] ?: throw IllegalArgumentException("Modelo no registrado: $modelId")
}

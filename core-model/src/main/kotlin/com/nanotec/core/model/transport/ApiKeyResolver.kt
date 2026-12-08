package com.nanotec.core.model.transport

import com.nanotec.core.model.ProviderKind

fun interface ApiKeyResolver {
    suspend fun resolveKey(provider: ProviderKind): String?

    /** Resuelve la clave de una configuración concreta; por defecto cae a la clave por tipo. */
    suspend fun resolveKey(provider: ProviderKind, keyRef: String?): String? = resolveKey(provider)
}

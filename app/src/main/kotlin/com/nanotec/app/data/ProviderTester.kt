package com.nanotec.app.data

import com.nanotec.core.model.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class ProviderTestResult(val ok: Boolean, val latencyMs: Long, val message: String)

/**
 * "Probar" conexión: una petición de solo lectura al listado de modelos del proveedor, con su clave.
 * Mide la latencia y distingue clave rechazada, endpoint inexistente y fallos de red.
 */
class ProviderTester(private val http: OkHttpClient) {

    suspend fun test(provider: CatalogProvider, apiKey: String?): ProviderTestResult = withContext(Dispatchers.IO) {
        val model = provider.models.firstOrNull() ?: return@withContext ProviderTestResult(false, 0, "Sin modelos en el catálogo")
        if (apiKey.isNullOrBlank()) return@withContext ProviderTestResult(false, 0, "Falta la API key")
        val base = model.baseUrl.trim().trimEnd('/')
        val request = when (model.kind) {
            ProviderKind.ANTHROPIC -> Request.Builder()
                .url((if (base.endsWith("/v1")) base else "$base/v1") + "/models?limit=1")
                .header("x-api-key", apiKey).header("anthropic-version", "2023-06-01")
            ProviderKind.GOOGLE -> Request.Builder()
                .url(base.removeSuffix("/v1beta").removeSuffix("/v1") + "/v1beta/models?pageSize=1")
                .header("x-goog-api-key", apiKey)
            else -> Request.Builder().url("$base/models").header("Authorization", "Bearer $apiKey")
        }.get().build()
        val started = System.nanoTime()
        try {
            http.newCall(request).execute().use { response ->
                val ms = (System.nanoTime() - started) / 1_000_000
                when {
                    response.isSuccessful -> ProviderTestResult(true, ms, "Conexión correcta")
                    response.code == 401 || response.code == 403 -> ProviderTestResult(false, ms, "Clave rechazada (${response.code})")
                    response.code == 404 -> ProviderTestResult(true, ms, "Servidor alcanzable (sin endpoint /models); la clave no se pudo verificar")
                    response.code == 429 -> ProviderTestResult(true, ms, "Servidor alcanzable (límite de uso 429)")
                    else -> ProviderTestResult(false, ms, "Error HTTP ${response.code}")
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            ProviderTestResult(false, (System.nanoTime() - started) / 1_000_000, "Tiempo de espera agotado")
        } catch (e: java.net.UnknownHostException) {
            ProviderTestResult(false, 0, "Sin conexión o proveedor inalcanzable")
        } catch (e: Exception) {
            ProviderTestResult(false, 0, "Fallo de red: ${e.javaClass.simpleName}")
        }
    }
}

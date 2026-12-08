package com.nanotec.app.data

import android.content.Context
import com.nanotec.core.model.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.zip.GZIPInputStream

data class CatalogModel(
    val id: String,
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val contextTokens: Int,
    val maxOutputTokens: Int,
    val free: Boolean,
    val reasoning: Boolean,
    /** El modelo acepta imágenes como entrada. */
    val vision: Boolean = false
)

data class CatalogProvider(
    val id: String,
    val name: String,
    val envVars: List<String>,
    val docUrl: String,
    val models: List<CatalogModel>
)

/**
 * Catálogo de proveedores y modelos, el mismo origen de datos que usa OpenCode (models.dev).
 * Trae un snapshot integrado (assets/catalog.json.gz, generado con tools/build_catalog.py desde el
 * repo de OpenCode) y se actualiza en segundo plano desde models.dev. El usuario solo elige
 * proveedor, pega su API key y escoge modelo: la URL y el protocolo salen del catálogo.
 */
class ModelCatalog(
    private val context: Context,
    private val http: OkHttpClient,
    private val cacheFile: File = File(context.filesDir, "catalog_live.json")
) {
    private val mutex = Mutex()
    private val _providers = MutableStateFlow<List<CatalogProvider>>(emptyList())
    val providers: StateFlow<List<CatalogProvider>> = _providers.asStateFlow()

    private val _status = MutableStateFlow("Cargando catálogo…")
    val status: StateFlow<String> = _status.asStateFlow()

    suspend fun ensureLoaded() {
        if (_providers.value.isNotEmpty()) return
        mutex.withLock {
            if (_providers.value.isNotEmpty()) return
            withContext(Dispatchers.IO) {
                val live = runCatching { if (cacheFile.exists()) parseLive(cacheFile.readText()) else null }.getOrNull()
                val list = live?.takeIf { it.size >= MIN_LIVE_PROVIDERS }
                    ?: runCatching { parseBundled(readBundled()) }.getOrDefault(emptyList())
                _providers.value = list
                _status.value = summary(list)
            }
        }
    }

    /** Descarga el catálogo vivo de models.dev como máximo una vez al día. */
    suspend fun refreshIfStale(force: Boolean = false) {
        ensureLoaded()
        val stale = !cacheFile.exists() || System.currentTimeMillis() - cacheFile.lastModified() > DAY_MS
        if (!force && !stale) return
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder().url(LIVE_URL).header("User-Agent", "NanotecAgent/0.4").build()
                val body = http.newCall(request).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    r.body?.string().orEmpty()
                }
                val list = parseLive(body)
                if (list.size >= MIN_LIVE_PROVIDERS) {
                    cacheFile.writeText(body)
                    _providers.value = list
                    _status.value = summary(list) + " · actualizado"
                } else error("catálogo incompleto")
            }.onFailure {
                _status.value = summary(_providers.value) + " · sin conexión al catálogo en vivo"
            }
        }
    }

    fun find(providerId: String, modelId: String): CatalogModel? =
        _providers.value.firstOrNull { it.id == providerId }?.models?.firstOrNull { it.id == modelId }

    private fun summary(list: List<CatalogProvider>) =
        "${list.size} proveedores · ${list.sumOf { it.models.size }} modelos"

    private fun readBundled(): String =
        GZIPInputStream(context.assets.open("catalog.json.gz")).bufferedReader().use { it.readText() }

    companion object {
        const val LIVE_URL = "https://models.dev/api.json"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val MIN_LIVE_PROVIDERS = 40
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun kindOf(proto: String) = when (proto) {
            "a" -> ProviderKind.ANTHROPIC
            "g" -> ProviderKind.GOOGLE
            else -> ProviderKind.OPENAI_COMPATIBLE
        }

        /** Formato compacto generado por tools/build_catalog.py. */
        fun parseBundled(text: String): List<CatalogProvider> {
            val root = json.parseToJsonElement(text).jsonObject
            return root["providers"]!!.jsonArray.map { p ->
                val o = p.jsonObject
                CatalogProvider(
                    id = o["id"]!!.jsonPrimitive.content,
                    name = o["name"]!!.jsonPrimitive.content,
                    envVars = o["env"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(),
                    docUrl = o["doc"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    models = o["models"]!!.jsonArray.map { m ->
                        val mo = m.jsonObject
                        CatalogModel(
                            id = mo["id"]!!.jsonPrimitive.content,
                            name = mo["n"]!!.jsonPrimitive.content,
                            kind = kindOf(mo["p"]!!.jsonPrimitive.content),
                            baseUrl = mo["u"]!!.jsonPrimitive.content,
                            contextTokens = mo["c"]?.jsonPrimitive?.intOrNull ?: 0,
                            maxOutputTokens = mo["o"]?.jsonPrimitive?.intOrNull ?: 0,
                            free = mo["f"]?.jsonPrimitive?.intOrNull == 1,
                            reasoning = mo["r"]?.jsonPrimitive?.intOrNull == 1,
                            vision = mo["v"]?.jsonPrimitive?.intOrNull == 1
                        )
                    }
                )
            }.sortedBy { it.name.lowercase() }
        }

        private val npmDefaultUrl = mapOf(
            "@ai-sdk/openai" to "https://api.openai.com/v1",
            "@ai-sdk/anthropic" to "https://api.anthropic.com/v1",
            "@ai-sdk/google" to "https://generativelanguage.googleapis.com/v1beta",
            "@openrouter/ai-sdk-provider" to "https://openrouter.ai/api/v1",
            "@ai-sdk/xai" to "https://api.x.ai/v1",
            "@ai-sdk/mistral" to "https://api.mistral.ai/v1",
            "@ai-sdk/groq" to "https://api.groq.com/openai/v1",
            "@ai-sdk/deepinfra" to "https://api.deepinfra.com/v1/openai",
            "@ai-sdk/cerebras" to "https://api.cerebras.ai/v1",
            "@ai-sdk/togetherai" to "https://api.together.xyz/v1"
        )
        private val unsupportedNpm = listOf("bedrock", "azure", "vertex", "gateway")

        /** Formato v1 de models.dev (/api.json): proveedor -> modelos, con `npm` y `api`. */
        fun parseLive(text: String): List<CatalogProvider> {
            val root = json.parseToJsonElement(text).jsonObject
            return root.values.mapNotNull { pe ->
                val p = pe as? JsonObject ?: return@mapNotNull null
                val id = p["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val models = (p["models"] as? JsonObject)?.values?.mapNotNull { me ->
                    val m = me as? JsonObject ?: return@mapNotNull null
                    if (m["tool_call"]?.jsonPrimitive?.booleanOrNull != true) return@mapNotNull null
                    if (m["status"]?.jsonPrimitive?.contentOrNull == "deprecated") return@mapNotNull null
                    val mp = m["provider"] as? JsonObject
                    val npm = mp?.get("npm")?.jsonPrimitive?.contentOrNull ?: p["npm"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (unsupportedNpm.any { npm.contains(it) }) return@mapNotNull null
                    val url = mp?.get("api")?.jsonPrimitive?.contentOrNull
                        ?: p["api"]?.jsonPrimitive?.contentOrNull
                        ?: npmDefaultUrl[npm]
                        ?: return@mapNotNull null
                    val kind = when {
                        npm.contains("anthropic") -> ProviderKind.ANTHROPIC
                        npm == "@ai-sdk/google" -> ProviderKind.GOOGLE
                        else -> ProviderKind.OPENAI_COMPATIBLE
                    }
                    val limit = m["limit"] as? JsonObject
                    val cost = m["cost"] as? JsonObject
                    CatalogModel(
                        id = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                        name = m["name"]?.jsonPrimitive?.contentOrNull ?: m["id"]!!.jsonPrimitive.content,
                        kind = kind,
                        baseUrl = url,
                        contextTokens = limit?.get("context")?.jsonPrimitive?.intOrNull ?: 0,
                        maxOutputTokens = limit?.get("output")?.jsonPrimitive?.intOrNull ?: 0,
                        free = cost != null && cost["input"]?.jsonPrimitive?.doubleOrNull == 0.0 && cost["output"]?.jsonPrimitive?.doubleOrNull == 0.0,
                        reasoning = m["reasoning"]?.jsonPrimitive?.booleanOrNull == true,
                        vision = ((m["modalities"] as? JsonObject)?.get("input") as? JsonArray)
                            ?.any { it.jsonPrimitive.contentOrNull == "image" } == true
                    )
                }?.sortedBy { it.name.lowercase() } ?: emptyList()
                if (models.isEmpty()) return@mapNotNull null
                CatalogProvider(
                    id = id,
                    name = p["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    envVars = (p["env"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    docUrl = p["doc"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    models = models
                )
            }.sortedBy { it.name.lowercase() }
        }
    }
}

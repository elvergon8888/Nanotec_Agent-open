package com.nanotec.app.mcp

import com.nanotec.core.mcp.McpConnectionState
import com.nanotec.core.mcp.McpRemoteTool
import com.nanotec.core.mcp.McpServerConfig
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.memory.vault.SecretVault
import com.nanotec.core.security.PolicyEffect
import com.nanotec.core.security.RuleScope
import com.nanotec.core.security.RuleStore
import com.nanotec.core.security.SafeErrorSanitizer
import com.nanotec.core.security.StoredPermissionRule
import com.nanotec.core.tools.McpProxyTool
import com.nanotec.core.tools.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class McpServerEntry(
    val name: String,
    val url: String,
    val transport: McpTransportType = McpTransportType.HTTP_STREAMABLE,
    val allowLocalNetwork: Boolean = false,
    val autoApprove: Boolean = false,
    val enabled: Boolean = true
)

data class McpServerStatus(
    val entry: McpServerEntry,
    val state: McpConnectionState = McpConnectionState.DISCONNECTED,
    val tools: List<McpRemoteTool> = emptyList(),
    val error: String? = null,
    /** Tiempo de conexión + listado de herramientas, en ms (null si aún no se midió). */
    val latencyMs: Long? = null
)

/**
 * Registro persistente de servidores MCP del usuario. Al conectar, descubre sus herramientas
 * (tools/list) y las expone al agente como herramientas nativas `<servidor>_<herramienta>`.
 * Los tokens se guardan cifrados en el SecretVault; el archivo de configuración no contiene secretos.
 */
class McpManager(
    private val store: McpServerStore,
    private val client: HardenedMcpClient,
    private val registry: ToolRegistry,
    private val vault: SecretVault,
    private val ruleStore: RuleStore,
    private val scope: CoroutineScope
) {
    private val _servers = MutableStateFlow<List<McpServerStatus>>(emptyList())
    val servers: StateFlow<List<McpServerStatus>> = _servers.asStateFlow()

    /** Último error de persistencia/configuración, en lenguaje comprensible (la UI lo muestra). */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    fun dismissError() { _error.value = null }

    /** Solo se permite guardar tras una carga correcta (o archivo inexistente): evita pisar datos válidos. */
    @Volatile private var canPersist = false
    private val mutex = Mutex()
    private val registeredTools = HashMap<String, Set<String>>()

    /** Carga la configuración guardada (fuera del hilo principal) y conecta los servidores habilitados. */
    fun start() {
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { store.load() }) {
                is McpLoadResult.Loaded -> {
                    canPersist = true
                    _servers.value = result.entries.map { McpServerStatus(it) }
                    result.entries.filter { it.enabled }.forEach { launch { connect(it.name) } }
                }
                McpLoadResult.Missing -> canPersist = true
                is McpLoadResult.Corrupt -> {
                    canPersist = true
                    _error.value = "La configuración de servidores MCP estaba dañada (${result.reason})." +
                        (result.quarantinedAs?.let { " Se guardó una copia como $it." } ?: "") +
                        " Vuelve a agregar tus servidores."
                }
                is McpLoadResult.ReadError -> {
                    canPersist = false
                    _error.value = "No se pudo leer la configuración MCP (${SafeErrorSanitizer.sanitize(result.reason)}). " +
                        "No se modificará hasta poder leerla; reinicia la app para reintentar."
                }
            }
        }
    }

    fun add(entry: McpServerEntry, token: String?) {
        scope.launch {
            val clean = entry.copy(name = sanitizeName(entry.name), url = entry.url.trim())
            if (!canPersist) {
                _error.value = "No se puede guardar: la configuración MCP no se pudo leer al iniciar."
                return@launch
            }
            val saved = mutex.withLock { saveEntry(clean, token) }
            if (!saved) return@launch
            applyAutoApprove(clean)
            if (clean.enabled) connect(clean.name)
        }
    }

    /** Guarda token + configuración. Si algo falla se revierte todo y se informa; no hay "éxito falso". */
    private suspend fun saveEntry(clean: McpServerEntry, token: String?): Boolean {
        val previous = _servers.value
        val hadToken = !vaultTokenOrNull(clean.name).isNullOrBlank()
        try {
            if (!token.isNullOrBlank()) vault.putProviderApiKey(vaultKey(clean.name), token.trim())
            val updated = previous.filterNot { it.entry.name == clean.name } + McpServerStatus(clean)
            _servers.value = updated
            withContext(Dispatchers.IO) { store.save(updated.map { it.entry }) }
            _error.value = null
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _servers.value = previous
            if (!token.isNullOrBlank() && !hadToken) runCatching { vault.deleteProviderApiKey(vaultKey(clean.name)) }
            _error.value = "No se pudo guardar el servidor MCP '${clean.name}': ${SafeErrorSanitizer.sanitize(e.message)}"
            return false
        }
    }

    private suspend fun vaultTokenOrNull(name: String): String? =
        try { vault.getProviderApiKey(vaultKey(name)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }

    fun remove(name: String) {
        scope.launch {
            if (!canPersist) {
                _error.value = "No se puede modificar: la configuración MCP no se pudo leer al iniciar."
                return@launch
            }
            mutex.withLock {
                val previous = _servers.value
                val updated = previous.filterNot { it.entry.name == name }
                try {
                    // Primero se guarda la configuración: si falla, no se toca nada más.
                    withContext(Dispatchers.IO) { store.save(updated.map { it.entry }) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = "No se pudo eliminar '$name': ${SafeErrorSanitizer.sanitize(e.message)}"
                    return@withLock
                }
                dropTools(name)
                client.disconnectServer(name)
                client.unregisterServer(name)
                try { vault.deleteProviderApiKey(vaultKey(name)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {
                    _error.value = "Se eliminó '$name', pero no se pudo borrar su token cifrado."
                }
                try { ruleStore.deleteRule(ruleId(name)) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {
                    _error.value = "Se eliminó '$name', pero no se pudo quitar su regla de auto-aprobación."
                }
                _servers.value = updated
            }
        }
    }

    fun setEnabled(name: String, enabled: Boolean) {
        scope.launch {
            if (!canPersist) {
                _error.value = "No se puede modificar: la configuración MCP no se pudo leer al iniciar."
                return@launch
            }
            val ok = mutex.withLock {
                val previous = _servers.value
                val updated = previous.map { if (it.entry.name == name) it.copy(entry = it.entry.copy(enabled = enabled)) else it }
                try {
                    withContext(Dispatchers.IO) { store.save(updated.map { it.entry }) }
                    _servers.value = updated
                    true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _error.value = "No se pudo guardar el cambio de '$name': ${SafeErrorSanitizer.sanitize(e.message)}"
                    false
                }
            }
            if (!ok) return@launch
            if (enabled) connect(name) else disconnect(name)
        }
    }

    fun reconnect(name: String) { scope.launch { connect(name) } }

    private suspend fun disconnect(name: String) {
        dropTools(name)
        client.disconnectServer(name)
        updateStatus(name) { it.copy(state = McpConnectionState.DISCONNECTED, tools = emptyList(), error = null) }
    }

    private suspend fun connect(name: String) {
        val entry = _servers.value.firstOrNull { it.entry.name == name }?.entry ?: return
        updateStatus(name) { it.copy(state = McpConnectionState.CONNECTING, error = null) }
        val token = runCatching { vault.getProviderApiKey(vaultKey(name)) }.getOrNull()
        val config = McpServerConfig(
            name = entry.name,
            transport = entry.transport,
            target = entry.url,
            headers = if (token.isNullOrBlank()) emptyMap() else mapOf("Authorization" to "Bearer $token"),
            allowLocalNetwork = entry.allowLocalNetwork
        )
        withContext(Dispatchers.IO) {
            try {
                client.disconnectServer(name)
                client.registerServer(config)
                val started = System.nanoTime()
                client.connect(name, SESSION, null, PROFILE).getOrThrow()
                val tools = client.listTools(name, SESSION, null, PROFILE).getOrThrow()
                val latency = (System.nanoTime() - started) / 1_000_000
                registerTools(name, tools)
                updateStatus(name) { it.copy(state = McpConnectionState.READY, tools = tools, error = null, latencyMs = latency) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                dropTools(name)
                updateStatus(name) {
                    it.copy(state = McpConnectionState.FAILED, tools = emptyList(), error = friendly(e))
                }
            }
        }
    }

    private fun friendly(e: Throwable): String {
        val base = SafeErrorSanitizer.sanitize(e.message)
        return if (e is java.net.ConnectException || base.contains("Fallo de red", ignoreCase = true)) {
            "$base. ¿Está el servidor encendido y la URL correcta? (revisa puerto y /mcp)"
        } else base
    }

    private fun registerTools(server: String, tools: List<McpRemoteTool>) {
        dropTools(server)
        val names = tools.map { t -> McpProxyTool(t).also { registry.replace(it) }.name }.toSet()
        registeredTools[server] = names
    }

    private fun dropTools(server: String) {
        registeredTools.remove(server)?.forEach { registry.unregister(it) }
    }

    private suspend fun applyAutoApprove(entry: McpServerEntry) {
        try {
            if (entry.autoApprove) {
                ruleStore.upsertRule(
                    StoredPermissionRule(
                        id = ruleId(entry.name), scope = RuleScope.GLOBAL, scopeId = null,
                        action = "mcp:call", resourcePattern = "mcp://${entry.name}/*",
                        policy = PolicyEffect.ALLOW, createdAt = System.currentTimeMillis(), expiresAt = null
                    )
                )
            } else {
                ruleStore.deleteRule(ruleId(entry.name))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // La auto-aprobación no quedó aplicada: se avisa en vez de aparentar que sí.
            _error.value = "No se pudo aplicar la aprobación automática de '${entry.name}'; cada llamada pedirá confirmación."
        }
    }

    private fun updateStatus(name: String, block: (McpServerStatus) -> McpServerStatus) {
        _servers.update { list -> list.map { if (it.entry.name == name) block(it) else it } }
    }

    companion object {
        private const val SESSION = "mcp-manager"
        private const val PROFILE = "ui"
        fun vaultKey(name: String) = "mcp:$name"
        fun ruleId(name: String) = "mcp-auto:$name"
        fun sanitizeName(raw: String): String =
            raw.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').ifEmpty { "mcp" }.take(32)
    }
}

package com.nanotec.core.security

/**
 * Políticas por defecto, al estilo OpenCode: permisivas para lo cotidiano y con confirmación para
 * lo peligroso. Antes la puerta denegaba TODO cuando no había reglas guardadas (y nunca se
 * sembraba ninguna), por lo que hasta enviar un mensaje aparecía "Bloqueado por política".
 *
 * Son reglas virtuales de ámbito GLOBAL y patrón "*": cualquier regla del usuario las supera
 * (un DENY siempre gana; con el mismo patrón gana la regla más reciente). Una acción
 * desconocida sigue denegándose (falla cerrado).
 */
class DefaultsRuleStore(
    private val delegate: RuleStore,
    private val defaults: Map<String, PolicyEffect> = DEFAULT_POLICIES,
    private val prefixDefaults: Map<String, PolicyEffect> = DEFAULT_PREFIX_POLICIES,
    /** Efecto para acciones sin default propio. null = falla cerrado (comportamiento original). */
    private val fallback: PolicyEffect? = null
) : RuleStore {

    override suspend fun currentRevision(): Long = delegate.currentRevision()

    override suspend fun findActiveRulesForAction(action: String, nowMs: Long): List<StoredPermissionRule> {
        val stored = delegate.findActiveRulesForAction(action, nowMs)
        val effect = defaults[action]
            ?: prefixDefaults.entries.firstOrNull { action.startsWith(it.key) }?.value
            ?: fallback
            ?: return stored
        return stored + StoredPermissionRule(
            id = "default:$action",
            scope = RuleScope.GLOBAL,
            scopeId = null,
            action = action,
            resourcePattern = "*",
            policy = effect,
            createdAt = 0L,
            expiresAt = null
        )
    }

    override suspend fun upsertRule(rule: StoredPermissionRule) = delegate.upsertRule(rule)
    override suspend fun deleteRule(ruleId: String) = delegate.deleteRule(ruleId)

    companion object {
        /** Modo abierto (como el agente build de OpenCode): todo permitido salvo reglas DENY del usuario. */
        val OPEN_POLICIES: Map<String, PolicyEffect> get() = DEFAULT_POLICIES + mapOf(
            "shell:exec" to PolicyEffect.ALLOW,
            "mcp:call" to PolicyEffect.ALLOW,
            "skill:install" to PolicyEffect.ALLOW
        )
        val OPEN_PREFIX_POLICIES: Map<String, PolicyEffect> get() = linkedMapOf(
            "device:" to PolicyEffect.ALLOW,
            "mcp:connect:" to PolicyEffect.ALLOW,
            "mcp:list_tools:" to PolicyEffect.ALLOW,
            "mcp:" to PolicyEffect.ALLOW
        )

        val DEFAULT_POLICIES: Map<String, PolicyEffect> = mapOf(
            // Acciones del propio usuario en la interfaz
            "ui:send_message" to PolicyEffect.ALLOW,
            "session:create" to PolicyEffect.ALLOW,
            "session:delete" to PolicyEffect.ALLOW,
            "provider:write" to PolicyEffect.ALLOW,
            "provider:select" to PolicyEffect.ALLOW,
            "provider:delete" to PolicyEffect.ALLOW,
            "settings:write" to PolicyEffect.ALLOW,
            "memory:write" to PolicyEffect.ALLOW,
            "memory:delete" to PolicyEffect.ALLOW,
            "policy:write" to PolicyEffect.ALLOW,
            "policy:delete" to PolicyEffect.ALLOW,
            "skill:toggle" to PolicyEffect.ALLOW,
            "skill:uninstall" to PolicyEffect.ALLOW,
            "skill:install" to PolicyEffect.ASK,
            "mcp:config:write" to PolicyEffect.ALLOW,
            "mcp:config:delete" to PolicyEffect.ALLOW,
            // Herramientas del agente (confinadas a la carpeta del proyecto)
            "fs:read" to PolicyEffect.ALLOW,
            "fs:write" to PolicyEffect.ALLOW,
            "git:read" to PolicyEffect.ALLOW,
            "git:write" to PolicyEffect.ALLOW,
            "net:fetch" to PolicyEffect.ALLOW,
            "net:search" to PolicyEffect.ALLOW,
            "todo:write" to PolicyEffect.ALLOW,
            // Lo que puede causar daño o filtrar datos pide confirmación
            "shell:exec" to PolicyEffect.ASK,
            "mcp:call" to PolicyEffect.ASK
        )

        // El orden importa: gana el primer prefijo que coincide.
        val DEFAULT_PREFIX_POLICIES: Map<String, PolicyEffect> = linkedMapOf(
            "device:" to PolicyEffect.ASK,
            // Conectar/listar servidores MCP que el usuario registró.
            "mcp:connect:" to PolicyEffect.ALLOW,
            "mcp:list_tools:" to PolicyEffect.ALLOW,
            // mcp:<servidor>:<herramienta> lo invoca solo McpCallTool/McpProxyTool, que ya piden
            // aprobación con la acción "mcp:call" (una sola confirmación por llamada).
            "mcp:" to PolicyEffect.ALLOW
        )
    }
}

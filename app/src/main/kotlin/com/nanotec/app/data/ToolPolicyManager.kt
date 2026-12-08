package com.nanotec.app.data

import com.nanotec.core.security.DefaultsRuleStore
import com.nanotec.core.security.PolicyEffect
import com.nanotec.core.security.RuleScope
import com.nanotec.core.security.RuleStore
import com.nanotec.core.security.StoredPermissionRule

/** Grupo de herramientas con una política única editable desde la pantalla "MCP y Herramientas". */
data class ToolGroup(val id: String, val title: String, val description: String, val actions: List<String>, val iconKey: String)

/**
 * Políticas de confirmación por grupo. Cada grupo escribe una regla GLOBAL por acción
 * (id `policy:<acción>`), que prevalece sobre los valores por defecto de [DefaultsRuleStore].
 * Permitido = ALLOW, Preguntar = ASK, Bloqueado = DENY (el DENY siempre gana en el motor).
 */
class ToolPolicyManager(
    private val ruleStore: RuleStore,
    private val deviceActions: () -> List<String>
) {
    val groups: List<ToolGroup>
        get() = listOf(
            ToolGroup("files", "Archivos y almacenamiento", "Lectura y escritura dentro del proyecto", listOf("fs:read", "fs:write"), "folder"),
            ToolGroup("shell", "Shell y Git", "Comandos y cambios en el repositorio", listOf("shell:exec", "git:write"), "terminal"),
            ToolGroup("web", "Búsqueda web", "Consultas y descargas HTTPS de solo lectura", listOf("net:fetch", "net:search"), "public"),
            ToolGroup("device", "Dispositivo y sensores", "Batería, red, portapapeles y sensores", deviceActions(), "phone")
        )

    /** Política vigente del grupo: la regla del usuario si existe; si no, la de por defecto (la más restrictiva del grupo). */
    suspend fun effectOf(group: ToolGroup): PolicyEffect {
        if (group.actions.isEmpty()) return PolicyEffect.ASK
        val effects = group.actions.map { action ->
            val rules = ruleStore.findActiveRulesForAction(action, System.currentTimeMillis())
            val own = rules.firstOrNull { it.id == ruleId(action) }
            own?.policy ?: DefaultsRuleStore.DEFAULT_POLICIES[action]
                ?: DefaultsRuleStore.DEFAULT_PREFIX_POLICIES.entries.firstOrNull { action.startsWith(it.key) }?.value
                ?: PolicyEffect.ASK
        }
        return when {
            effects.any { it == PolicyEffect.DENY } -> PolicyEffect.DENY
            effects.any { it == PolicyEffect.ASK } -> PolicyEffect.ASK
            else -> PolicyEffect.ALLOW
        }
    }

    /** Aplica la política a todas las acciones del grupo; lanza si alguna regla no se pudo guardar. */
    suspend fun apply(group: ToolGroup, effect: PolicyEffect) {
        val now = System.currentTimeMillis()
        group.actions.forEach { action ->
            ruleStore.upsertRule(
                StoredPermissionRule(
                    id = ruleId(action), scope = RuleScope.GLOBAL, scopeId = null, action = action,
                    resourcePattern = "*", policy = effect, createdAt = now, expiresAt = null
                )
            )
        }
    }

    private fun ruleId(action: String) = "policy:$action"
}

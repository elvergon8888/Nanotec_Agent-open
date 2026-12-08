package com.nanotec.core.security

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class PolicyEffect {
    ALLOW, ASK, DENY, ASK_ONCE, ALLOW_SESSION, ALLOW_PROJECT, DENY_ALWAYS, REQUIRE_BIOMETRIC
}

enum class RuleScope(val rank: Int) {
    GLOBAL(1), AGENT(2), PROJECT(3), SESSION(4), MANAGED_ADMIN(5)
}

data class StoredPermissionRule(
    val id: String,
    val scope: RuleScope,
    val scopeId: String?,
    val action: String,
    val resourcePattern: String,
    val policy: PolicyEffect,
    val createdAt: Long,
    val expiresAt: Long?
)

data class AuditRecord(
    val id: String,
    val sessionId: String?,
    val action: String,
    val canonicalResource: String,
    val resourceHashSha256: String,
    val decision: String,
    val tokenId: String?,
    val timestamp: Long
)

interface RuleStore {
    suspend fun currentRevision(): Long
    suspend fun findActiveRulesForAction(action: String, nowMs: Long): List<StoredPermissionRule>
    suspend fun upsertRule(rule: StoredPermissionRule)
    suspend fun deleteRule(ruleId: String)
}

fun interface AuditLogSink {
    suspend fun append(record: AuditRecord)
}

fun interface UserPromptBridge {
    suspend fun requestApproval(request: AuthorizationRequest): PolicyEffect
}

fun interface BiometricAuthenticator {
    suspend fun authenticate(title: String, subtitle: String): Boolean
}

data class AuthorizationRequest(
    val sessionId: String,
    val projectId: String?,
    val agentProfile: String,
    val action: String,
    val canonicalResources: List<String>,
    val resourceHashSha256: String,
    val previewSummary: String,
    val requiresBiometricHint: Boolean = false
)

data class AuthorizationToken(
    val tokenId: String,
    val action: String,
    val sessionId: String,
    val resourceHashSha256: String,
    val policyRevision: Long,
    val issuedAtMs: Long,
    val expiresAtMs: Long
)

sealed interface AuthorizationDecision {
    data class Approved(val token: AuthorizationToken, val ruleId: String?) : AuthorizationDecision
    data class Denied(val reason: String, val ruleId: String?, val userDeclined: Boolean) : AuthorizationDecision
}

class UserDeclinedCancellationException(message: String) :
    kotlinx.coroutines.CancellationException(message)

interface AuthorizationGate {
    suspend fun authorize(request: AuthorizationRequest): AuthorizationDecision
    suspend fun verifyAndConsume(
        token: AuthorizationToken,
        expectedAction: String,
        currentCanonicalResources: List<String>
    ): Result<Unit>
}

class InMemoryRuleStore : RuleStore {
    private val revision = AtomicLong(1L)
    private val rules = mutableListOf<StoredPermissionRule>()
    private val mutex = Mutex()

    override suspend fun currentRevision(): Long = revision.get()

    override suspend fun findActiveRulesForAction(action: String, nowMs: Long): List<StoredPermissionRule> =
        mutex.withLock {
            rules.filter { it.action == action && (it.expiresAt == null || it.expiresAt > nowMs) }
        }

    override suspend fun upsertRule(rule: StoredPermissionRule) {
        mutex.withLock {
            rules.removeAll { it.id == rule.id }
            rules.add(rule)
            revision.incrementAndGet()
        }
    }

    override suspend fun deleteRule(ruleId: String) {
        mutex.withLock {
            if (rules.removeAll { it.id == ruleId }) revision.incrementAndGet()
        }
    }
}

class StrictAuthorizationGate(
    private val ruleStore: RuleStore,
    private val auditSink: AuditLogSink,
    private val promptBridge: UserPromptBridge,
    private val biometric: BiometricAuthenticator,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : AuthorizationGate {
    private val mutex = Mutex()
    private val activeTokens = mutableMapOf<String, AuthorizationToken>()

    private data class Snapshot(val matched: StoredPermissionRule?, val revision: Long)

    override suspend fun authorize(request: AuthorizationRequest): AuthorizationDecision {
        if (request.canonicalResources.isEmpty()) {
            return auditDeny(request, "La solicitud no contiene recursos canónicos", null, false)
        }
        val suppliedHash = sha256Resources(request.canonicalResources)
        if (suppliedHash != request.resourceHashSha256) {
            return auditDeny(request, "El hash no corresponde a los recursos canónicos", null, false)
        }

        val initial = snapshot(request)
        val initialPolicy = initial.matched?.policy ?: PolicyEffect.DENY
        if (initialPolicy == PolicyEffect.DENY || initialPolicy == PolicyEffect.DENY_ALWAYS) {
            return auditDeny(request, "Bloqueado por política", initial.matched?.id, false)
        }

        var prompted = false
        var biometricPassed = false
        var requestedEffect = initialPolicy
        if (initialPolicy == PolicyEffect.ASK || initialPolicy == PolicyEffect.ASK_ONCE) {
            prompted = true
            requestedEffect = promptBridge.requestApproval(request)
            if (requestedEffect == PolicyEffect.ASK) {
                return auditDeny(request, "El diálogo no produjo una decisión válida", initial.matched?.id, true)
            }
            if (requestedEffect == PolicyEffect.DENY || requestedEffect == PolicyEffect.DENY_ALWAYS) {
                persistIfNeeded(requestedEffect, request)
                return auditDeny(request, "Rechazado por el usuario", initial.matched?.id, true)
            }
            persistIfNeeded(requestedEffect, request)
        }

        // Relee reglas y revisión después de persistir. Así ALLOW_SESSION/ALLOW_PROJECT no
        // invalidan su propio token y cualquier deny nuevo sigue ganando antes de emitirlo.
        val current = snapshot(request)
        if (!prompted && current.revision != initial.revision) {
            return auditDeny(request, "La política cambió; repita la autorización", current.matched?.id, false)
        }
        val currentPolicy = current.matched?.policy ?: PolicyEffect.DENY
        if (currentPolicy == PolicyEffect.DENY || currentPolicy == PolicyEffect.DENY_ALWAYS) {
            return auditDeny(request, "Bloqueado por política revisada", current.matched?.id, false)
        }

        val biometricRequired = request.requiresBiometricHint ||
            requestedEffect == PolicyEffect.REQUIRE_BIOMETRIC ||
            currentPolicy == PolicyEffect.REQUIRE_BIOMETRIC
        if (biometricRequired) {
            biometricPassed = biometric.authenticate("Autorización Nanotec", request.previewSummary)
            if (!biometricPassed) {
                return auditDeny(request, "Biometría fallida", current.matched?.id, true)
            }
        }

        val token = mutex.withLock {
            val issued = clockMs()
            AuthorizationToken(
                tokenId = UUID.randomUUID().toString(),
                action = request.action,
                sessionId = request.sessionId,
                resourceHashSha256 = suppliedHash,
                policyRevision = current.revision,
                issuedAtMs = issued,
                expiresAtMs = issued + TOKEN_TTL_MS
            ).also { activeTokens[it.tokenId] = it }
        }
        auditSink.append(
            AuditRecord(
                id = UUID.randomUUID().toString(),
                sessionId = request.sessionId,
                action = request.action,
                canonicalResource = request.canonicalResources.joinToString(";"),
                resourceHashSha256 = suppliedHash,
                decision = if (biometricPassed) "BIOMETRIC_VERIFIED" else "ALLOWED",
                tokenId = token.tokenId,
                timestamp = clockMs()
            )
        )
        return AuthorizationDecision.Approved(token, current.matched?.id)
    }

    override suspend fun verifyAndConsume(
        token: AuthorizationToken,
        expectedAction: String,
        currentCanonicalResources: List<String>
    ): Result<Unit> {
        val currentHash = sha256Resources(currentCanonicalResources)
        val failure = mutex.withLock {
            val stored = activeTokens.remove(token.tokenId)
                ?: return@withLock "Token inexistente o ya consumido"
            val currentRevision = ruleStore.currentRevision()
            when {
                clockMs() >= stored.expiresAtMs -> "Token expirado (>30s)"
                stored.action != expectedAction -> "Acción inválida"
                stored.policyRevision != currentRevision -> "Política modificada post-autorización"
                currentHash != stored.resourceHashSha256 -> "Recurso modificado post-autorización"
                else -> null
            }
        }
        if (failure != null) {
            auditSink.append(
                AuditRecord(
                    id = UUID.randomUUID().toString(),
                    sessionId = token.sessionId,
                    action = expectedAction,
                    canonicalResource = currentCanonicalResources.joinToString(";"),
                    resourceHashSha256 = currentHash,
                    decision = "TOKEN_REJECTED",
                    tokenId = token.tokenId,
                    timestamp = clockMs()
                )
            )
            return Result.failure(SecurityException(failure))
        }
        return Result.success(Unit)
    }

    private suspend fun snapshot(request: AuthorizationRequest): Snapshot {
        repeat(MAX_SNAPSHOT_ATTEMPTS) {
            val before = ruleStore.currentRevision()
            val matched = resolvePrecedence(
                ruleStore.findActiveRulesForAction(request.action, clockMs()),
                request
            )
            val after = ruleStore.currentRevision()
            if (before == after) return Snapshot(matched, after)
        }
        // Ante cambios continuos se falla cerrado, no con una instantánea potencialmente obsoleta.
        return Snapshot(null, ruleStore.currentRevision())
    }

    private fun resolvePrecedence(
        rules: List<StoredPermissionRule>,
        request: AuthorizationRequest
    ): StoredPermissionRule? {
        val applicable = rules.filter { rule ->
            val scopeMatches = when (rule.scope) {
                RuleScope.MANAGED_ADMIN, RuleScope.GLOBAL -> true
                RuleScope.AGENT -> rule.scopeId == request.agentProfile
                RuleScope.PROJECT -> rule.scopeId == request.projectId
                RuleScope.SESSION -> rule.scopeId == request.sessionId
            }
            scopeMatches && request.canonicalResources.all { matchesPattern(rule.resourcePattern, it) }
        }
        if (applicable.isEmpty()) return null
        return applicable.maxWithOrNull(
            compareBy<StoredPermissionRule>(
                { it.policy == PolicyEffect.DENY || it.policy == PolicyEffect.DENY_ALWAYS },
                { !it.resourcePattern.contains('*') },
                { it.resourcePattern.replace("*", "").length },
                { it.createdAt },
                { it.scope.rank }
            )
        )
    }

    private fun matchesPattern(pattern: String, target: String): Boolean {
        if (pattern == "*") return true
        if (!pattern.contains('*')) return pattern == target
        val expression = buildString {
            append('^')
            pattern.forEach { char ->
                if (char == '*') append(".*") else append(Regex.escape(char.toString()))
            }
            append('$')
        }
        return Regex(expression).matches(target)
    }

    private suspend fun persistIfNeeded(choice: PolicyEffect, request: AuthorizationRequest) {
        val targetScope = when (choice) {
            PolicyEffect.ALLOW_SESSION -> RuleScope.SESSION to request.sessionId
            PolicyEffect.ALLOW_PROJECT -> RuleScope.PROJECT to (request.projectId ?: return)
            PolicyEffect.DENY_ALWAYS -> RuleScope.PROJECT to (request.projectId ?: request.sessionId)
            else -> return
        }
        request.canonicalResources.forEach { resource ->
            ruleStore.upsertRule(
                StoredPermissionRule(
                    id = UUID.randomUUID().toString(),
                    scope = targetScope.first,
                    scopeId = targetScope.second,
                    action = request.action,
                    resourcePattern = resource,
                    policy = if (choice == PolicyEffect.DENY_ALWAYS) PolicyEffect.DENY_ALWAYS else PolicyEffect.ALLOW,
                    createdAt = clockMs(),
                    expiresAt = null
                )
            )
        }
    }

    private suspend fun auditDeny(
        request: AuthorizationRequest,
        reason: String,
        ruleId: String?,
        userDeclined: Boolean
    ): AuthorizationDecision.Denied {
        val safeReason = SafeErrorSanitizer.sanitize(reason)
        auditSink.append(
            AuditRecord(
                id = UUID.randomUUID().toString(),
                sessionId = request.sessionId,
                action = request.action,
                canonicalResource = request.canonicalResources.joinToString(";"),
                resourceHashSha256 = request.resourceHashSha256,
                decision = "DENIED",
                tokenId = null,
                timestamp = clockMs()
            )
        )
        return AuthorizationDecision.Denied(safeReason, ruleId, userDeclined)
    }

    companion object {
        private const val TOKEN_TTL_MS = 30_000L
        private const val MAX_SNAPSHOT_ATTEMPTS = 5

        fun sha256(input: String): String =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        fun sha256Resources(resources: List<String>): String =
            sha256(resources.sorted().joinToString("\n"))
    }
}

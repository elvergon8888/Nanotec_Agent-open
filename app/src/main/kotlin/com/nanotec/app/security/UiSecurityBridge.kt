package com.nanotec.app.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.nanotec.core.security.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume

data class PendingApprovalState(
    val request: AuthorizationRequest,
    val riskLevel: String,
    val deferred: CompletableDeferred<PolicyEffect>
)

class UiApprovalBridge : UserPromptBridge {
    private val queueMutex = Mutex()
    private val _pending = MutableStateFlow<PendingApprovalState?>(null)
    val pending: StateFlow<PendingApprovalState?> = _pending.asStateFlow()

    override suspend fun requestApproval(request: AuthorizationRequest): PolicyEffect =
        queueMutex.withLock {
            val def = CompletableDeferred<PolicyEffect>()
            val risk = when {
                request.action.startsWith("shell:") || request.action.startsWith("policy:") -> "ALTO"
                request.action.startsWith("fs:write") || request.action.startsWith("mcp:") -> "MEDIO"
                else -> "BAJO"
            }
            _pending.value = PendingApprovalState(request, risk, def)
            try {
                def.await()
            } finally {
                _pending.value = null
            }
        }

    fun resolve(effect: PolicyEffect) {
        _pending.value?.deferred?.complete(effect)
    }
}

class AndroidBiometricAuthenticator(
    private val activityProvider: () -> FragmentActivity?
) : BiometricAuthenticator {
    override suspend fun authenticate(title: String, subtitle: String): Boolean =
        withContext(Dispatchers.Main) {
            val activity = activityProvider() ?: return@withContext false
            val mgr = BiometricManager.from(activity)
            if (mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
                return@withContext false
            }
            suspendCancellableCoroutine { cont ->
                val prompt = BiometricPrompt(
                    activity,
                    ContextCompat.getMainExecutor(activity),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                )
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle.take(120))
                    .setNegativeButtonText("Cancelar")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .build()
                prompt.authenticate(info)
                cont.invokeOnCancellation { prompt.cancelAuthentication() }
            }
        }
}

internal suspend fun authorizeUiAction(
    gate: AuthorizationGate,
    auditSink: AuditLogSink,
    sessionId: String,
    action: String,
    resource: String,
    preview: String,
    requiresBiometric: Boolean = false
): Result<AuthorizationToken> {
    val hash = StrictAuthorizationGate.sha256(resource)
    val req = AuthorizationRequest(sessionId, null, "ui", action, listOf(resource), hash, preview, requiresBiometric)
    val token = when (val dec = gate.authorize(req)) {
        is AuthorizationDecision.Denied -> {
            auditSink.append(AuditRecord(UUID.randomUUID().toString(), sessionId, action, resource, hash, "UI_DENIED", null, System.currentTimeMillis()))
            return Result.failure(SecurityException(SafeErrorSanitizer.sanitize(dec.reason)))
        }
        is AuthorizationDecision.Approved -> dec.token
    }
    return gate.verifyAndConsume(token, action, listOf(resource)).fold(
        onSuccess = {
            auditSink.append(AuditRecord(UUID.randomUUID().toString(), sessionId, action, resource, hash, "UI_EXECUTED", token.tokenId, System.currentTimeMillis()))
            Result.success(token)
        },
        onFailure = { err ->
            auditSink.append(AuditRecord(UUID.randomUUID().toString(), sessionId, action, resource, hash, "UI_TOKEN_REJECTED", token.tokenId, System.currentTimeMillis()))
            Result.failure(SecurityException(SafeErrorSanitizer.sanitize(err.message)))
        }
    )
}

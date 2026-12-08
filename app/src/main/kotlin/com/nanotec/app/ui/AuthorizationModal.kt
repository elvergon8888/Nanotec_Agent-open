package com.nanotec.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nanotec.app.R
import com.nanotec.app.security.PendingApprovalState
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.theme.NanotecTheme
import com.nanotec.core.security.PolicyEffect

/** Modal de autorización (modal-alert del diseño): se muestra sobre cualquier pantalla. */
@Composable
fun AuthorizationModal(pending: PendingApprovalState, onDecision: (PolicyEffect) -> Unit) {
    val warning = NanotecTheme.extra.warning
    AlertDialog(
        onDismissRequest = { onDecision(PolicyEffect.DENY) },
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        icon = { NIcon(R.drawable.ic_gpp_maybe, tint = warning, size = 28.dp) },
        title = { Text("Autorizar acción (${pending.riskLevel})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(pending.request.action, style = NanotecText.monoMd)
                Text(pending.request.canonicalResources.joinToString("\n").take(600), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (pending.request.requiresBiometricHint) {
                    Text("Se solicitará biometría tras aprobar.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onDecision(PolicyEffect.ASK_ONCE) }) { Text("Aprobar y ejecutar") }
        },
        dismissButton = {
            Column {
                TextButton(onClick = { onDecision(PolicyEffect.DENY) }) { Text("Denegar") }
                TextButton(onClick = { onDecision(PolicyEffect.ALLOW_SESSION) }) { Text("Permitir en esta sesión") }
            }
        }
    )
}

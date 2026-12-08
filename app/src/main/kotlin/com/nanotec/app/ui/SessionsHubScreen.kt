package com.nanotec.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nanotec.app.R
import com.nanotec.app.security.PendingApprovalState
import com.nanotec.app.security.UiApprovalBridge
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.viewmodel.*
import com.nanotec.core.security.PolicyEffect
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** "Sesiones y Seguridad": servicio en primer plano, solicitudes del AuthorizationGate, proyectos y sesiones. */
@Composable
fun SessionsHubScreen(
    sessionVm: SessionViewModel,
    chatVm: ChatViewModel,
    projectVm: ProjectViewModel?,
    approvalBridge: UiApprovalBridge,
    onOpenChat: () -> Unit,
    onNavigate: (String) -> Unit,
    onPickFolder: () -> Unit
) {
    val sessions by sessionVm.sessions.collectAsState()
    val chat by chatVm.state.collectAsState()
    val pending by approvalBridge.pending.collectAsState()
    val recents = projectVm?.recents?.collectAsState()?.value.orEmpty()
    val currentProject = projectVm?.projectRoot?.collectAsState()?.value
    val running = chat.status == SessionRunStatus.RUNNING
    var menu by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }

    val elapsed by produceState(0L, chat.runStartedAt) {
        val start = chat.runStartedAt
        while (start != null) { value = (System.currentTimeMillis() - start) / 1000; delay(1000) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        NanotecTopBar(
            title = "Sesiones y Seguridad",
            subtitle = "SessionExecutionCoordinator · AuthorizationGate",
            actions = {
                Box {
                    IconButton(onClick = { menu = true }) { NIcon(R.drawable.ic_more_vert, contentDescription = "Más") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        listOf(
                            "project" to "Proyecto y almacenamiento", "settings" to "Ajustes", "memory" to "Memoria",
                            "skills" to "Skills", "trace" to "Traza de ejecución", "status" to "Estado del motor", "tools_permissions" to "Reglas de permisos"
                        ).forEach { (route, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; onNavigate(route) }) }
                    }
                }
            }
        )
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { ForegroundServiceCard(running, elapsed) { chatVm.stopSession() } }
            item { GateCard(pending, approvalBridge) }

            item { SectionTitle("Proyectos y sesiones") }
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = currentProject == null, onClick = { projectVm?.useInternal() }, label = { Text("workspace interno") },
                        shape = RoundedCornerShape(8.dp), leadingIcon = { NIcon(R.drawable.ic_folder, size = 16.dp) }
                    )
                    recents.forEach { path ->
                        FilterChip(
                            selected = currentProject == path, onClick = { projectVm?.selectProject(path) }, label = { Text(path.substringAfterLast('/')) },
                            shape = RoundedCornerShape(8.dp), leadingIcon = { NIcon(R.drawable.ic_folder_open, size = 16.dp) }
                        )
                    }
                    AssistChip(onClick = onPickFolder, label = { Text("Elegir carpeta") }, leadingIcon = { NIcon(R.drawable.ic_add, size = 16.dp) }, shape = RoundedCornerShape(8.dp))
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newTitle, onValueChange = { newTitle = it }, singleLine = true, modifier = Modifier.weight(1f),
                        placeholder = { Text("Título de la nueva sesión") }, shape = RoundedCornerShape(12.dp)
                    )
                    IconTextButton(R.drawable.ic_add, "Nueva", onClick = { sessionVm.createSession(newTitle); newTitle = "" })
                }
            }
            if (sessions.isEmpty()) item {
                Text("Aún no hay sesiones guardadas. La conversación actual se guarda al enviar el primer mensaje.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(sessions, key = { it.id }) { s ->
                SessionCard(s, active = s.id == chat.sessionId, onOpen = { chatVm.setSession(s.id); onOpenChat() }, onDelete = { sessionVm.deleteSession(s.id) })
            }
        }
    }
}

@Composable
private fun ForegroundServiceCard(running: Boolean, elapsed: Long, onStop: () -> Unit) {
    NanotecCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NIcon(R.drawable.ic_bolt, tint = MaterialTheme.colorScheme.tertiary)
                Text("Servicio en primer plano", style = MaterialTheme.typography.titleMedium)
            }
            if (running) StatusPill("Activo", Tone.Success) else StatusPill("Inactivo", Tone.Neutral)
        }
        if (running) {
            Text(String.format(Locale.US, "Ejecutando · %02d:%02d", elapsed / 60, elapsed % 60), style = NanotecText.monoMd)
            Text("El agente sigue trabajando aunque salgas de la app.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                onClick = onStop,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
            ) { NIcon(R.drawable.ic_stop, size = 18.dp); Spacer(Modifier.width(6.dp)); Text("Detener agente") }
        } else {
            Text("Se inicia automáticamente al enviar un mensaje y se detiene al terminar.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GateCard(pending: PendingApprovalState?, bridge: UiApprovalBridge) {
    NanotecCard(
        container = if (pending != null) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
        borderColor = if (pending != null) com.nanotec.app.theme.NanotecTheme.extra.warning else MaterialTheme.colorScheme.outlineVariant
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NIcon(R.drawable.ic_gpp_maybe, tint = if (pending != null) com.nanotec.app.theme.NanotecTheme.extra.warning else MaterialTheme.colorScheme.onSurfaceVariant)
            Text("AuthorizationGate", style = MaterialTheme.typography.titleMedium)
        }
        if (pending == null) {
            Text("Sin solicitudes pendientes.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(pending.request.action, style = NanotecText.monoMd)
            Text(pending.request.canonicalResources.joinToString("\n").take(400), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { bridge.resolve(PolicyEffect.DENY) }) { Text("Denegar") }
                Button(onClick = { bridge.resolve(PolicyEffect.ASK_ONCE) }) { Text("Aprobar y ejecutar") }
            }
        }
    }
}

@Composable
private fun SessionCard(s: SessionSummaryUi, active: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val whenText = remember(s.lastActivityMs) { SimpleDateFormat("d MMM · HH:mm", Locale.getDefault()).format(Date(s.lastActivityMs)) }
    NanotecCard(
        onClick = onOpen,
        borderColor = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    if (active) Tag("Activa", Tone.Primary)
                }
                Text("${s.messageCount} mensajes · $whenText", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                IconButton(onClick = { menu = true }) { NIcon(R.drawable.ic_more_vert, contentDescription = "Opciones de sesión") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Abrir") }, onClick = { menu = false; onOpen() })
                    DropdownMenuItem(text = { Text("Eliminar") }, leadingIcon = { NIcon(R.drawable.ic_delete, size = 18.dp) }, onClick = { menu = false; onDelete() })
                }
            }
        }
    }
}

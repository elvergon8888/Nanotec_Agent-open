package com.nanotec.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nanotec.app.R
import com.nanotec.app.data.ToolGroup
import com.nanotec.app.mcp.McpServerEntry
import com.nanotec.app.mcp.McpServerStatus
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.viewmodel.McpManagerViewModel
import com.nanotec.app.viewmodel.ToolPolicyViewModel
import com.nanotec.core.mcp.McpConnectionState
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.security.PolicyEffect

private data class ServerDraft(val name: String = "", val url: String = "", val transport: McpTransportType = McpTransportType.HTTP_STREAMABLE)

/** "MCP y Herramientas": servidores conectados (con sus herramientas descubiertas) y permisos por grupo. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpHubScreen(viewModel: McpManagerViewModel, policyVm: ToolPolicyViewModel) {
    val servers by viewModel.servers.collectAsState()
    val error by viewModel.error.collectAsState()
    val effects by policyVm.effects.collectAsState()
    val policyError by policyVm.error.collectAsState()
    var draft by remember { mutableStateOf<ServerDraft?>(null) }

    val active = servers.count { it.state == McpConnectionState.READY }
    val toolCount = servers.sumOf { it.tools.size }

    Column(modifier = Modifier.fillMaxSize()) {
        NanotecTopBar(
            title = "MCP y Herramientas",
            subtitle = "$active ${if (active == 1) "servidor activo" else "servidores activos"} · $toolCount herramientas",
            actions = { IconTextButton(R.drawable.ic_add, "Servidor", onClick = { draft = ServerDraft() }) }
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            error?.let { item { ErrorBanner(it, viewModel::dismissError) } }
            policyError?.let { item { ErrorBanner(it, policyVm::dismissError) } }

            item { SectionTitle("Servidores MCP", trailing = "Streamable HTTP · SSE") }
            if (servers.isEmpty()) item {
                Text(
                    "Aún no hay servidores. Agrega uno con su URL (también local) y, si lo pide, su token.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(servers, key = { it.entry.name }) { ServerCard(it, viewModel) }

            if (servers.none { it.entry.name == "termux" }) item {
                NanotecCard(container = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        NIcon(R.drawable.ic_terminal, tint = MaterialTheme.colorScheme.primary, size = 28.dp)
                        Column(Modifier.weight(1f)) {
                            Text("Termux MCP Preset", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Ejecuta tu servidor MCP en Termux y exponlo por HTTP en 127.0.0.1. Android no permite lanzar procesos de Termux por stdio desde otra app.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(onClick = { draft = ServerDraft("termux", "http://127.0.0.1:8765/sse", McpTransportType.HTTP_SSE) }) { Text("Agregar preset") }
                }
            }

            item { SectionTitle("Permisos de herramientas") }
            items(policyVm.groups, key = { it.id }) { group -> PolicyRow(group, effects[group.id] ?: PolicyEffect.ASK) { policyVm.set(group, it) } }
        }
    }

    draft?.let { initial ->
        ModalBottomSheet(onDismissRequest = { draft = null }, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            AddServerForm(initial) { entry, token -> viewModel.add(entry, token); draft = null }
        }
    }
}

@Composable
private fun ServerCard(s: McpServerStatus, vm: McpManagerViewModel) {
    var inspect by remember { mutableStateOf(false) }
    val ok = s.state == McpConnectionState.READY
    NanotecCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) { NIcon(R.drawable.ic_hub, tint = MaterialTheme.colorScheme.primary, size = 22.dp) }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.entry.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    Tag(if (s.entry.transport == McpTransportType.HTTP_SSE) "SSE" else "HTTP", Tone.Neutral, mono = true)
                }
                Text(s.entry.url, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            when (s.state) {
                McpConnectionState.READY -> StatusPill("Conectado", Tone.Success)
                McpConnectionState.CONNECTING -> StatusPill("Conectando", Tone.Warning)
                McpConnectionState.FAILED -> StatusPill("Error", Tone.Error)
                McpConnectionState.DISCONNECTED -> StatusPill(if (s.entry.enabled) "Sin conexión" else "Desactivado", Tone.Neutral)
            }
        }
        s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        if (ok) {
            Text("${s.tools.size} herramientas expuestas", style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                s.tools.take(4).forEach { Tag(it.toolName, Tone.Primary, mono = true) }
                if (s.tools.size > 4) Tag("+${s.tools.size - 4}", Tone.Neutral, mono = true)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(s.latencyMs?.let { "Latencia: $it ms" } ?: "—", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                if (s.tools.isNotEmpty()) TextButton(onClick = { inspect = !inspect }) { Text(if (inspect) "Ocultar" else "Inspeccionar") }
                TextButton(onClick = { vm.reconnect(s.entry.name) }) { Text("Reconectar") }
                TextButton(onClick = { vm.setEnabled(s.entry.name, !s.entry.enabled) }) { Text(if (s.entry.enabled) "Desactivar" else "Activar") }
                TextButton(onClick = { vm.remove(s.entry.name) }) { Text("Eliminar", color = MaterialTheme.colorScheme.error) }
            }
        }
        if (inspect) s.tools.forEach { t ->
            Column(Modifier.padding(vertical = 2.dp)) {
                Text(t.toolName, style = NanotecText.monoSm)
                if (t.description.isNotBlank()) Text(t.description.take(140), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PolicyRow(group: ToolGroup, effect: PolicyEffect, onChange: (PolicyEffect) -> Unit) {
    val icon = when (group.iconKey) {
        "folder" -> R.drawable.ic_folder_open
        "terminal" -> R.drawable.ic_terminal
        "public" -> R.drawable.ic_public
        else -> R.drawable.ic_smartphone
    }
    NanotecCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NIcon(icon, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 24.dp)
            Column(Modifier.weight(1f)) {
                Text(group.title, style = MaterialTheme.typography.titleSmall)
                Text(group.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(PolicyEffect.ALLOW to "Permitido", PolicyEffect.ASK to "Preguntar", PolicyEffect.DENY to "Bloqueado").forEach { (value, label) ->
                FilterChip(
                    selected = effect == value, onClick = { onChange(value) }, label = { Text(label) }, shape = RoundedCornerShape(8.dp),
                    leadingIcon = if (effect == value) ({ NIcon(R.drawable.ic_check, size = 16.dp) }) else null
                )
            }
        }
    }
}

@Composable
private fun AddServerForm(initial: ServerDraft, onAdd: (McpServerEntry, String?) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var url by remember { mutableStateOf(initial.url) }
    var token by remember { mutableStateOf("") }
    var transport by remember { mutableStateOf(initial.transport) }
    var lan by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Agregar servidor MCP", style = MaterialTheme.typography.titleLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AssistChip(onClick = { name = "opencode-bridge"; url = "http://127.0.0.1:8765/mcp"; transport = McpTransportType.HTTP_STREAMABLE }, label = { Text("OpenCode MCP Bridge") })
            AssistChip(onClick = { name = "termux"; url = "http://127.0.0.1:8765/sse"; transport = McpTransportType.HTTP_SSE }, label = { Text("Termux (SSE)") })
        }
        OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("URL (https://… o http://127.0.0.1:puerto/mcp)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            value = token, onValueChange = { token = it }, label = { Text("Token Bearer (opcional)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = transport == McpTransportType.HTTP_STREAMABLE, onClick = { transport = McpTransportType.HTTP_STREAMABLE }, label = { Text("HTTP (/mcp)") })
            FilterChip(selected = transport == McpTransportType.HTTP_SSE, onClick = { transport = McpTransportType.HTTP_SSE }, label = { Text("SSE clásico") })
        }
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = lan, onCheckedChange = { lan = it }); Text("Permitir red local (LAN)", style = MaterialTheme.typography.bodyMedium) }
        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = auto, onCheckedChange = { auto = it }); Text("Aprobar sus herramientas automáticamente", style = MaterialTheme.typography.bodyMedium) }
        Button(enabled = name.isNotBlank() && url.isNotBlank(), onClick = { onAdd(McpServerEntry(name, url, transport, lan, auto), token.ifBlank { null }) }) {
            Text("Guardar y conectar")
        }
    }
}

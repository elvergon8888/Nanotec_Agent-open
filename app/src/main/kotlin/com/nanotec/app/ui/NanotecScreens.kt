package com.nanotec.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.nanotec.app.security.PendingApprovalState
import com.nanotec.app.theme.ThemeMode
import com.nanotec.app.viewmodel.*
import com.nanotec.core.mcp.McpServerConfig
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.security.PolicyEffect

@Composable
fun ToolCallCard(item: ToolCallUiItem) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(item.name, style = MaterialTheme.typography.titleMedium)
                AssistChip(onClick = { expanded = !expanded }, label = { Text(item.status.name) })
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Args: ${item.argumentsJson}", style = MaterialTheme.typography.labelSmall)
                    item.resultText?.let { Text("Resultado: $it", style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

@Composable
fun SessionListScreen(viewModel: SessionViewModel, onOpenSession: (String) -> Unit) {
    val sessions by viewModel.sessions.collectAsState()
    var newTitle by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = newTitle, onValueChange = { newTitle = it }, modifier = Modifier.weight(1f), placeholder = { Text("Nueva sesión") })
            Button(onClick = { viewModel.createSession(newTitle); newTitle = "" }) { Text("Crear") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(sessions, key = { it.id }) { s ->
                Card(modifier = Modifier.fillMaxWidth().clickable { onOpenSession(s.id) }) {
                    Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text(s.title, style = MaterialTheme.typography.titleMedium)
                            Text("${s.id.take(8)} · ${s.status}", style = MaterialTheme.typography.labelSmall)
                        }
                        TextButton(onClick = { viewModel.deleteSession(s.id) }) { Text("Eliminar") }
                    }
                }
            }
        }
    }
}

@Composable
fun McpServerScreen(viewModel: McpViewModel) {
    val servers by viewModel.servers.collectAsState()
    var name by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nombre MCP") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = target, onValueChange = { target = it }, label = { Text("Endpoint / Comando") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            if (name.isNotBlank() && target.isNotBlank()) {
                viewModel.addOrUpdateServer(McpServerConfig(name.trim(), McpTransportType.HTTP_SSE, target.trim()))
                name = ""; target = ""
            }
        }) { Text("Agregar MCP") }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(servers, key = { it.config.name }) { srv ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("${srv.config.name} (${srv.config.transport.name})")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (srv.connected) Button(onClick = { viewModel.disconnect(srv.config.name) }) { Text("Desconectar") }
                            else Button(onClick = { viewModel.connectAndDiscover(srv.config.name) }) { Text("Conectar") }
                            TextButton(onClick = { viewModel.removeServer(srv.config.name) }) { Text("Eliminar") }
                        }
                        srv.tools.forEach { t -> Text("• ${t.toolName}", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(viewModel: SettingsViewModel) {
    val state by viewModel.state.collectAsState()
    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Tema", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { mode ->
                FilterChip(selected = state.themeMode == mode, onClick = { viewModel.setTheme(mode) }, label = { Text(mode.name) })
            }
        }
        Text("Idioma actual: ${state.language}")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { viewModel.setLanguage("es") }) { Text("Español") }
            Button(onClick = { viewModel.setLanguage("en") }) { Text("English") }
        }
        Text("Reglas activas: ${state.activeRules.size}")
        state.errorBanner?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

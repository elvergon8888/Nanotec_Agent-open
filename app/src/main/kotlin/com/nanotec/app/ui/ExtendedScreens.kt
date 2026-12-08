package com.nanotec.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.nanotec.app.domain.*
import com.nanotec.app.viewmodel.*
import com.nanotec.core.model.ProviderKind
import com.nanotec.core.security.PolicyEffect
import com.nanotec.core.security.RuleScope
import com.nanotec.core.security.StoredPermissionRule
import java.util.UUID

@Composable
fun AgentStatusScreen(viewModel: AgentStatusViewModel) {
    val st by viewModel.status.collectAsState()
    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Estado del Motor", style = MaterialTheme.typography.titleMedium)
        if (st == null) {
            Text("Inicializando telemetría...")
        } else {
            val s = st!!
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Ejecución: ${s.engineState}")
                    Text("Proveedor / Modelo: ${s.activeProvider.name} · ${s.activeModelId}")
                    Text("Contexto: ${s.contextUsedTokens} / ${s.contextWindowTokens} tokens")
                    Text("Tokens acumulados (suma de todos los pasos): in=${s.totalInputTokens} · out=${s.totalOutputTokens}")
                    s.lastSafeError?.let { Text("Último error: $it", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
fun MemoryScreen(viewModel: MemoryViewModel) {
    val entries by viewModel.entries.collectAsState()
    val err by viewModel.error.collectAsState()
    var query by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = query, onValueChange = { query = it; viewModel.search(it) }, label = { Text("Buscar memoria / contexto") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Título") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = content, onValueChange = { content = it }, label = { Text("Conocimiento") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            if (title.isNotBlank() && content.isNotBlank()) {
                viewModel.saveEntry(MemoryEntryUi(UUID.randomUUID().toString(), "PROJECT", title, content, System.currentTimeMillis()))
                title = ""; content = ""
            }
        }) { Text("Guardar en Memoria") }
        err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(entries, key = { it.id }) { e ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text("${e.title} (${e.scope})", style = MaterialTheme.typography.titleMedium)
                        Text(e.content, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { viewModel.deleteEntry(e.id) }) { Text("Eliminar") }
                    }
                }
            }
        }
    }
}

@Composable
fun ToolsPermissionsScreen(viewModel: ToolsPermissionsViewModel) {
    val tools by viewModel.tools.collectAsState()
    val rules by viewModel.rules.collectAsState()
    val err by viewModel.error.collectAsState()
    var selectedAction by remember { mutableStateOf("fs:write") }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Herramientas y Políticas", style = MaterialTheme.typography.titleMedium)
        err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = selectedAction, onValueChange = { selectedAction = it }, modifier = Modifier.weight(1f), label = { Text("Acción") })
            Button(onClick = { viewModel.loadRulesFor(selectedAction) }) { Text("Cargar") }
            Button(onClick = {
                viewModel.saveRule(StoredPermissionRule(UUID.randomUUID().toString(), RuleScope.PROJECT, "p1", selectedAction, "*", PolicyEffect.ALLOW, System.currentTimeMillis(), null))
            }) { Text("+Allow") }
        }
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(tools, key = { it.name }) { t ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text("${t.name} [${t.actionName}]")
                        Text(t.description, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            items(rules, key = { it.id }) { r ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${r.scope}:${r.policy} -> ${r.resourcePattern}", fontFamily = FontFamily.Monospace)
                    TextButton(onClick = { viewModel.removeRule(r.id, r.action) }) { Text("Quitar") }
                }
            }
        }
    }
}

@Composable
fun ExecutionTraceScreen(viewModel: ExecutionTraceViewModel) {
    val trace by viewModel.trace.collectAsState()
    var filter by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value = filter, onValueChange = { filter = it; viewModel.setFilter(it) }, label = { Text("Filtrar acción (AuditLog)") }, modifier = Modifier.fillMaxWidth())
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(trace, key = { it.id }) { rec ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text("${rec.decision} · ${rec.action}", style = MaterialTheme.typography.titleMedium)
                        Text(rec.canonicalResource, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
fun ProvidersScreen(viewModel: ProvidersViewModel) {
    val providers by viewModel.providers.collectAsState()
    val err by viewModel.error.collectAsState()
    var modelId by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("https://api.anthropic.com/v1") }
    var apiKey by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(ProviderKind.ANTHROPIC) }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Proveedores y Modelos", style = MaterialTheme.typography.titleMedium)
        // Presets: rellenan tipo y endpoint (NVIDIA NIM, OpenRouter, etc. son compatibles con OpenAI).
        val presets = listOf(
            Triple("NVIDIA", ProviderKind.OPENAI_COMPATIBLE, "https://integrate.api.nvidia.com/v1"),
            Triple("OpenAI", ProviderKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1"),
            Triple("OpenRouter", ProviderKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1"),
            Triple("Anthropic", ProviderKind.ANTHROPIC, "https://api.anthropic.com/v1"),
            Triple("Gemini", ProviderKind.GOOGLE, "https://generativelanguage.googleapis.com"),
            Triple("Ollama", ProviderKind.LOCAL_OLLAMA, "http://127.0.0.1:11434")
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            presets.forEach { (label, k, url) ->
                AssistChip(onClick = { kind = k; baseUrl = url }, label = { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            ProviderKind.entries.forEach { k ->
                FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k.name) })
            }
        }
        OutlinedTextField(value = modelId, onValueChange = { modelId = it }, label = { Text("Model ID") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text("Endpoint") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, label = { Text("API Key (Keystore)") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            if (modelId.isNotBlank()) {
                viewModel.saveProvider(ProviderConfigUi(UUID.randomUUID().toString(), kind, modelId, baseUrl, null, 4096, false), apiKey.ifBlank { null })
                modelId = ""; apiKey = ""
            }
        }) { Text("Guardar Proveedor") }
        err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(providers, key = { it.id }) { p ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("${p.provider.name}: ${p.modelId}")
                            Text(p.baseUrl, style = MaterialTheme.typography.labelSmall)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Button(onClick = { viewModel.selectModel(p.id, p.modelId) }) {
                                Text(if (p.isSelected) "Activo" else "Usar")
                            }
                            TextButton(onClick = { viewModel.deleteProvider(p.id) }) { Text("Quitar") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SkillsScreen(viewModel: SkillsViewModel) {
    val skills by viewModel.skills.collectAsState()
    val err by viewModel.error.collectAsState()
    var name by remember { mutableStateOf("") }
    var uri by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Habilidades (Skills)", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nombre Skill") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = uri, onValueChange = { uri = it }, label = { Text("Ruta / URI") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            if (name.isNotBlank()) {
                viewModel.installOrConfigure(SkillUi(UUID.randomUUID().toString(), name, "Skill instalada", uri, true, "{}"))
                name = ""; uri = ""
            }
        }) { Text("Instalar Skill") }
        err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(skills, key = { it.id }) { sk ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text(sk.name, style = MaterialTheme.typography.titleMedium)
                            Text(sk.sourceUri, style = MaterialTheme.typography.labelSmall)
                        }
                        Row {
                            Switch(checked = sk.enabled, onCheckedChange = { viewModel.toggle(sk.id, it) })
                            TextButton(onClick = { viewModel.uninstall(sk.id) }) { Text("Quitar") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ProjectScreen(
    viewModel: com.nanotec.app.viewmodel.ProjectViewModel,
    onPickFolder: () -> Unit,
    onGrantStorage: () -> Unit
) {
    val root by viewModel.projectRoot.collectAsState()
    val hasAccess by viewModel.hasAccess.collectAsState()
    val message by viewModel.message.collectAsState()

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Carpeta de proyecto", style = MaterialTheme.typography.titleMedium)
        Text(
            "El agente lee y escribe archivos solo dentro de esta carpeta (cada escritura pide aprobación).",
            style = MaterialTheme.typography.bodySmall
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (root == null) "Carpeta interna de la app" else "Carpeta elegida", style = MaterialTheme.typography.labelSmall)
                Text(root ?: viewModel.internalPath, fontFamily = FontFamily.Monospace)
            }
        }
        Text(
            if (hasAccess) "Acceso a archivos: concedido" else "Acceso a archivos: falta conceder",
            color = if (hasAccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        if (!hasAccess) {
            Button(onClick = onGrantStorage) { Text("Conceder acceso a archivos") }
        }
        Button(onClick = onPickFolder) { Text("Elegir carpeta…") }
        if (root != null) {
            OutlinedButton(onClick = viewModel::useInternal) { Text("Volver a la carpeta interna") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

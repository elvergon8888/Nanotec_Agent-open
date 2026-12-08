package com.nanotec.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import com.nanotec.app.data.CatalogModel
import com.nanotec.app.data.CatalogProvider
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.viewmodel.ModelsViewModel
import com.nanotec.core.model.ProviderKind

private enum class CapabilityFilter(val label: String) { ALL("Todos"), TOOLS("Tools"), VISION("Visión"), LOCAL("Local") }

private fun protocolLabel(kind: ProviderKind) = when (kind) {
    ProviderKind.ANTHROPIC -> "Messages API"
    ProviderKind.GOOGLE -> "Generative Language"
    ProviderKind.LOCAL_OLLAMA -> "Ollama"
    ProviderKind.OPENAI_COMPATIBLE -> "Chat Completions"
}

private fun ctxLabel(n: Int) = when {
    n >= 1_000_000 -> "${n / 1_000_000}M ctx"
    n >= 1_000 -> "${n / 1_000}k ctx"
    else -> ""
}

private fun isLocal(m: CatalogModel) =
    m.kind == ProviderKind.LOCAL_OLLAMA || m.baseUrl.contains("127.0.0.1") || m.baseUrl.contains("localhost")

/** "Modelos y Proveedores": catálogo de modelos de los proveedores conectados y gestión de claves. */
@Composable
fun ModelsHubScreen(viewModel: ModelsViewModel, onCustomProvider: () -> Unit) {
    val providers by viewModel.providers.collectAsState()
    val connected by viewModel.connected.collectAsState()
    val activeId by viewModel.activeId.collectAsState()
    val masks by viewModel.masks.collectAsState()
    val tests by viewModel.tests.collectAsState()
    val message by viewModel.message.collectAsState()
    val status by viewModel.catalogStatus.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var connectQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(CapabilityFilter.ALL) }
    var keyDialogFor by remember { mutableStateOf<CatalogProvider?>(null) }

    val q = query.trim().lowercase()
    val models = remember(providers, connected, q, filter) {
        providers.filter { it.id in connected }.flatMap { p -> p.models.map { p to it } }
            .filter { (_, m) -> q.isEmpty() || m.name.lowercase().contains(q) || m.id.lowercase().contains(q) }
            .filter { (_, m) ->
                when (filter) {
                    CapabilityFilter.ALL, CapabilityFilter.TOOLS -> true
                    CapabilityFilter.VISION -> m.vision
                    CapabilityFilter.LOCAL -> isLocal(m)
                }
            }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        NanotecTopBar(
            title = "Modelos y Proveedores",
            subtitle = "ModelCatalog · DynamicProviderRegistry",
            actions = { IconTextButton(R.drawable.ic_add, "Proveedor", onClick = { tab = 1 }) }
        )
        // Pestañas segmentadas
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
                .clip8().background8(MaterialTheme.colorScheme.surfaceContainerLow).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf("Catálogo (${models.size})", "Proveedores y claves").forEachIndexed { index, label ->
                val selected = tab == index
                Surface(
                    onClick = { tab = index },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent
                ) {
                    Text(
                        label, modifier = Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            }
        }

        message?.let { Box(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) { StatusPill(it, Tone.Primary, dot = false) } }

        if (tab == 0) {
            CatalogTab(models, activeId, connected.isEmpty(), q, query, { query = it }, filter, { filter = it }, viewModel, onConnect = { tab = 1 })
        } else {
            ProvidersTab(
                providers, connected, masks, tests, connectQuery, { connectQuery = it }, status,
                onEdit = { keyDialogFor = it }, onTest = viewModel::test, onRemove = viewModel::disconnect, onCustom = onCustomProvider
            )
        }
    }

    keyDialogFor?.let { provider ->
        var key by remember(provider.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { keyDialogFor = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = { NIcon(R.drawable.ic_key, tint = MaterialTheme.colorScheme.primary, size = 28.dp) },
            title = { Text("Conectar ${provider.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Solo necesitas tu API key. La URL y los modelos vienen del catálogo.", style = MaterialTheme.typography.bodyMedium)
                    provider.envVars.firstOrNull()?.let { Text(it, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    OutlinedTextField(
                        value = key, onValueChange = { key = it }, label = { Text("API key") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
                    )
                    if (provider.docUrl.isNotBlank()) Text(provider.docUrl, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                Button(enabled = key.isNotBlank(), onClick = { viewModel.connect(provider, key); keyDialogFor = null }) { Text("Guardar clave") }
            },
            dismissButton = { TextButton(onClick = { keyDialogFor = null }) { Text("Cancelar") } }
        )
    }
}

private fun Modifier.clip8() = this.then(Modifier.clip(RoundedCornerShape(12.dp)))
private fun Modifier.background8(color: androidx.compose.ui.graphics.Color) = this.then(Modifier.background(color))

@Composable
private fun CatalogTab(
    models: List<Pair<CatalogProvider, CatalogModel>>,
    activeId: String,
    noProviders: Boolean,
    q: String,
    query: String,
    onQuery: (String) -> Unit,
    filter: CapabilityFilter,
    onFilter: (CapabilityFilter) -> Unit,
    viewModel: ModelsViewModel,
    onConnect: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            OutlinedTextField(
                value = query, onValueChange = onQuery, singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Buscar modelo") }, shape = RoundedCornerShape(12.dp),
                leadingIcon = { NIcon(R.drawable.ic_search) }
            )
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CapabilityFilter.entries.forEach { f ->
                    FilterChip(
                        selected = filter == f, onClick = { onFilter(f) }, label = { Text(f.label) }, shape = RoundedCornerShape(8.dp),
                        leadingIcon = if (filter == f) ({ NIcon(R.drawable.ic_check, size = 16.dp) }) else null
                    )
                }
            }
        }
        if (noProviders) item {
            NanotecCard {
                Text("Aún no hay proveedores conectados", style = MaterialTheme.typography.titleMedium)
                Text("Conecta uno con tu API key para ver sus modelos aquí.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onConnect) { Text("Conectar proveedor") }
            }
        } else if (models.isEmpty()) item {
            Text("Ningún modelo coincide con el filtro.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(models.take(300), key = { (p, m) -> "${p.id}::${m.id}" }) { (provider, model) ->
            val active = activeId == ModelsViewModel.configId(provider.id, model.id)
            NanotecCard(
                onClick = { viewModel.select(provider, model) },
                container = if (active) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
                borderColor = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(model.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                            if (active) Tag("Predeterminado", Tone.Primary)
                        }
                        Text("${provider.name} · ${protocolLabel(model.kind)}", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(ctxLabel(model.contextTokens), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Tag("Tool Calling")
                    if (model.vision) Tag("Visión")
                    if (model.reasoning) Tag("Razonamiento")
                    Tag("Streaming")
                    if (isLocal(model)) Tag("Local", Tone.Tertiary)
                    if (model.free) Tag("Sin coste", Tone.Success)
                }
            }
        }
        if (models.size > 300) item { Text("Mostrando 300 de ${models.size}; usa la búsqueda para acotar.", style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun ProvidersTab(
    providers: List<CatalogProvider>,
    connected: Set<String>,
    masks: Map<String, String>,
    tests: Map<String, ModelsViewModel.TestUi>,
    connectQuery: String,
    onConnectQuery: (String) -> Unit,
    status: String,
    onEdit: (CatalogProvider) -> Unit,
    onTest: (CatalogProvider) -> Unit,
    onRemove: (CatalogProvider) -> Unit,
    onCustom: () -> Unit
) {
    val mine = remember(providers, connected) { providers.filter { it.id in connected } }
    val cq = connectQuery.trim().lowercase()
    val others = remember(providers, connected, cq) {
        providers.filter { it.id !in connected && (cq.isEmpty() || it.name.lowercase().contains(cq) || it.id.contains(cq)) }
            .sortedBy { it.name.lowercase() }.take(30)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                NIcon(R.drawable.ic_encrypted, tint = MaterialTheme.colorScheme.primary)
                Text("Credenciales cifradas con Android Keystore (AES-256-GCM). Una clave por proveedor.", style = MaterialTheme.typography.bodyMedium)
            }
        }
        items(mine, key = { "c-" + it.id }) { provider ->
            val test = tests[provider.id]
            NanotecCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(provider.name, style = MaterialTheme.typography.titleMedium)
                        Text(provider.models.firstOrNull()?.baseUrl.orEmpty(), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    when {
                        test?.running == true -> StatusPill("Probando…", Tone.Neutral, dot = false)
                        test?.ok == false -> StatusPill("Error", Tone.Error)
                        else -> StatusPill("Activa", Tone.Success)
                    }
                }
                Text(masks[provider.id] ?: "••••••••", style = NanotecText.monoMd)
                test?.takeIf { !it.running && it.message.isNotBlank() }?.let {
                    Text(
                        it.message + if (it.latencyMs > 0) " · ${it.latencyMs} ms" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it.ok == true) NanotecTheme_success() else MaterialTheme.colorScheme.error
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onEdit(provider) }) { Text("Editar") }
                    TextButton(onClick = { onTest(provider) }, enabled = test?.running != true) { Text("Probar") }
                    TextButton(onClick = { onRemove(provider) }) { Text("Quitar", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        item { SectionTitle("Conectar proveedor", trailing = status) }
        item {
            OutlinedTextField(
                value = connectQuery, onValueChange = onConnectQuery, singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Buscar proveedor (OpenAI, NVIDIA, OpenRouter…)") }, shape = RoundedCornerShape(12.dp),
                leadingIcon = { NIcon(R.drawable.ic_search) }
            )
        }
        items(others, key = { "o-" + it.id }) { provider ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onEdit(provider) }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(Modifier.weight(1f)) {
                    Text(provider.name, style = MaterialTheme.typography.titleSmall)
                    Text("${provider.models.size} modelos", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                NIcon(R.drawable.ic_chevron_right, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { TextButton(onClick = onCustom) { Text("Proveedor personalizado (URL propia)") } }
    }
}

@Composable
private fun NanotecTheme_success() = com.nanotec.app.theme.NanotecTheme.extra.success

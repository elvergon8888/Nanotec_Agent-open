package com.nanotec.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nanotec.app.R
import com.nanotec.app.data.AttachmentProcessor
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.theme.NanotecTheme
import com.nanotec.app.viewmodel.*
import com.nanotec.core.model.ImageAttachments
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val LocalAttachmentProcessor = staticCompositionLocalOf<AttachmentProcessor?> { null }

private sealed interface ChatBlock {
    val key: String
    data class User(val item: ChatItemUi.UserMsg) : ChatBlock { override val key get() = item.id }
    data class Assistant(val item: ChatItemUi.AssistantMsg) : ChatBlock { override val key get() = item.id }
    /** Herramientas consecutivas se agrupan en una tarjeta "AgentLoop". */
    data class Tools(val items: List<ChatItemUi.ToolMsg>) : ChatBlock { override val key get() = "tools-" + items.first().id }
}

private fun groupBlocks(items: List<ChatItemUi>): List<ChatBlock> {
    val out = mutableListOf<ChatBlock>()
    var tools = mutableListOf<ChatItemUi.ToolMsg>()
    fun flush() { if (tools.isNotEmpty()) { out.add(ChatBlock.Tools(tools)); tools = mutableListOf() } }
    items.forEach { item ->
        when (item) {
            is ChatItemUi.ToolMsg -> tools.add(item)
            is ChatItemUi.UserMsg -> { flush(); out.add(ChatBlock.User(item)) }
            is ChatItemUi.AssistantMsg -> { flush(); out.add(ChatBlock.Assistant(item)) }
        }
    }
    flush()
    return out
}

private fun formatTokens(n: Int): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 10_000 -> "${n / 1000}k"
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1000.0)
    else -> "$n"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(viewModel: ChatViewModel, modelsVm: ModelsViewModel?, onManageModels: () -> Unit) {
    val state by viewModel.state.collectAsState()
    val activeModel = modelsVm?.activeModel?.collectAsState()?.value
    val processor = LocalAttachmentProcessor.current
    val scope = rememberCoroutineScope()
    var input by rememberSaveable { mutableStateOf("") }
    var showModels by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val running = state.status == SessionRunStatus.RUNNING
    val blocks = remember(state.items) { groupBlocks(state.items) }

    // Cronómetro del servicio en primer plano (indicador bolt + mm:ss de la barra superior).
    val elapsedSeconds by produceState(0L, state.runStartedAt) {
        val start = state.runStartedAt
        while (start != null) {
            value = (System.currentTimeMillis() - start) / 1000
            delay(1000)
        }
    }

    LaunchedEffect(blocks.size, state.items.lastOrNull()) {
        if (blocks.isNotEmpty()) listState.animateScrollToItem(blocks.lastIndex)
    }

    fun handlePicked(uris: List<Uri>) {
        if (uris.isEmpty() || processor == null) return
        scope.launch {
            val result = processor.process(uris)
            val images = result.attachments.filter { it.kind == AttachmentKind.IMAGE }
            val canSeeImages = activeModel?.vision ?: true
            val accepted = if (images.isNotEmpty() && !canSeeImages) {
                viewModel.showError("El modelo activo (${activeModel?.modelName}) no acepta imágenes. Elige uno con visión o adjunta texto.")
                result.attachments.filter { it.kind == AttachmentKind.TEXT }
            } else result.attachments
            viewModel.addAttachments(accepted)
            if (result.errors.isNotEmpty()) viewModel.showError(result.errors.joinToString("\n"))
        }
    }
    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { handlePicked(it) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { handlePicked(it) }

    val projectName = state.projectRoot?.substringAfterLast('/') ?: "workspace interno"

    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        NanotecTopBar(
            title = "Nanotec Agent",
            subtitle = "$projectName · ${state.sessionId.take(8)}",
            leading = {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) { NIcon(R.drawable.ic_terminal, tint = MaterialTheme.colorScheme.primary, size = 22.dp) }
            },
            actions = {
                if (running) {
                    val (bg, fg) = toneColors(Tone.Tertiary)
                    Row(
                        Modifier.clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        NIcon(R.drawable.ic_bolt, tint = fg, size = 16.dp)
                        Text(String.format(Locale.US, "%02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60), style = NanotecText.monoSm, color = fg)
                    }
                }
            }
        )

        // Selector rápido de modelo y proveedor + uso de contexto
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AssistChip(
                    onClick = { showModels = true },
                    leadingIcon = { NIcon(R.drawable.ic_neurology, size = 18.dp, tint = MaterialTheme.colorScheme.primary) },
                    label = {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(activeModel?.modelName ?: "Elegir modelo", maxLines = 1, style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(max = 150.dp))
                            if (activeModel != null) Text(activeModel.providerName, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    },
                    trailingIcon = { NIcon(R.drawable.ic_expand_more, size = 18.dp) },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.weight(1f, fill = false)
                )
                Box {
                    AssistChip(
                        onClick = { if (!running) modeMenu = true },
                        label = { Text(if (state.mode == "plan") "Plan" else "Build", style = MaterialTheme.typography.labelLarge) },
                        shape = RoundedCornerShape(8.dp)
                    )
                    DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                        DropdownMenuItem(text = { Text("Build — edita y ejecuta") }, onClick = { modeMenu = false; viewModel.setMode("build") })
                        DropdownMenuItem(text = { Text("Plan — solo lectura") }, onClick = { modeMenu = false; viewModel.setMode("plan") })
                    }
                }
                Spacer(Modifier.weight(1f))
                val window = activeModel?.contextTokens ?: 0
                if (window > 0) {
                    Text("${formatTokens(state.contextTokens)} / ${formatTokens(window)}", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }

        state.errorBanner?.let {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { ErrorBanner(it, viewModel::dismissError) }
        }

        if (blocks.isEmpty()) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
            ) {
                NIcon(R.drawable.ic_terminal, tint = MaterialTheme.colorScheme.primary, size = 40.dp)
                Spacer(Modifier.height(12.dp))
                Text("Nanotec Agent", style = MaterialTheme.typography.headlineLarge)
                Text("Agente de código en tu teléfono", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Text(
                    "Pídeme que explore tu proyecto, corrija un bug o cree algo nuevo. Adjunta fotos o archivos con el clip. " +
                        "Plan solo lee y analiza; Build edita y ejecuta.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                items(blocks, key = { it.key }) { block ->
                    when (block) {
                        is ChatBlock.User -> UserBubble(block.item.text)
                        is ChatBlock.Tools -> AgentLoopCard(block.items.map { it.tool }, running)
                        is ChatBlock.Assistant -> AssistantArticle(block.item)
                    }
                }
                if (running) item(key = "stream") { StreamingIndicator(blocks.lastOrNull()) }
            }
        }

        TodoPanel(state.items)

        // Dock inferior: adjuntos + entrada
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (state.pending.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) { state.pending.forEach { a -> PendingChip(a) { viewModel.removeAttachment(a.id) } } }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box {
                        IconButton(onClick = { attachMenu = true }) { NIcon(R.drawable.ic_attach_file, size = 22.dp) }
                        DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Foto o imagen") },
                                leadingIcon = { NIcon(R.drawable.ic_image, size = 18.dp) },
                                onClick = { attachMenu = false; pickImages.launch(arrayOf("image/*")) }
                            )
                            DropdownMenuItem(
                                text = { Text("Documento o archivo") },
                                leadingIcon = { NIcon(R.drawable.ic_description, size = 18.dp) },
                                onClick = { attachMenu = false; pickFiles.launch(arrayOf("*/*")) }
                            )
                        }
                    }
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("Pregunta o pide un cambio…") },
                        modifier = Modifier.weight(1f),
                        maxLines = 6,
                        shape = RoundedCornerShape(12.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent
                        )
                    )
                    if (running) {
                        FilledIconButton(
                            onClick = viewModel::stopSession,
                            colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
                        ) { NIcon(R.drawable.ic_stop, size = 22.dp, contentDescription = "Detener agente") }
                    }
                    FilledIconButton(
                        onClick = { viewModel.sendMessage(input); input = "" },
                        enabled = !running && (input.isNotBlank() || state.pending.isNotEmpty())
                    ) { NIcon(R.drawable.ic_arrow_upward, size = 22.dp, contentDescription = "Enviar") }
                }
            }
        }
    }

    if (showModels && modelsVm != null) {
        ModelPickerSheet(modelsVm = modelsVm, onDismiss = { showModels = false }, onManage = { showModels = false; onManageModels() })
    }
}

@Composable
private fun UserBubble(text: String) {
    val (visible, images) = remember(text) { ImageAttachments.split(text) }
    val files = remember(text) { Regex("<attached_file name=\"([^\"]*)\">").findAll(visible).map { it.groupValues[1] }.toList() }
    val body = remember(visible) { visible.replace(Regex("<attached_file name=\"[^\"]*\">[\\s\\S]*?</attached_file>"), "").trim() }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            modifier = Modifier.fillMaxWidth(0.85f)
                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 4.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (body.isNotEmpty()) Text(body, color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge)
            if (images.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                images.forEach { Thumbnail(it.path, 72) }
            }
            files.forEach {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    NIcon(R.drawable.ic_description, size = 14.dp, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    Text(it, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
        }
    }
}

/** Tarjeta "AgentLoop · N herramientas": estado de cada llamada con icono, resumen mono y latencia. */
@Composable
private fun AgentLoopCard(tools: List<ToolCallUiItem>, runActive: Boolean) {
    val inProgress = tools.any { it.status == ToolCallStatus.RUNNING || it.status == ToolCallStatus.PENDING }
    val failed = tools.count { it.status == ToolCallStatus.FAILED }
    NanotecCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NIcon(R.drawable.ic_deployed_code, tint = MaterialTheme.colorScheme.primary)
                Text("AgentLoop · ${tools.size} ${if (tools.size == 1) "herramienta" else "herramientas"}", style = MaterialTheme.typography.titleMedium)
            }
            when {
                inProgress -> Text("En curso", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.primary)
                failed > 0 -> Text("$failed con error", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.error)
                else -> Text("Completado", style = NanotecText.monoSm, color = NanotecTheme.extra.success)
            }
        }
        tools.forEach { ToolRow(it) }
    }
}

@Composable
private fun toolIcon(name: String): Int = when {
    name == "shell" || name.startsWith("git_") -> R.drawable.ic_terminal
    name == "todowrite" -> R.drawable.ic_checklist
    name.startsWith("web_") -> R.drawable.ic_public
    name.startsWith("device_") -> R.drawable.ic_smartphone
    name.contains("_") && name !in setOf("read_file", "write_file", "edit_file", "list_dir") -> R.drawable.ic_hub
    else -> R.drawable.ic_description
}

@Composable
private fun ToolRow(tool: ToolCallUiItem) {
    var open by remember { mutableStateOf(false) }
    val (title, detail) = remember(tool.name, tool.argumentsJson) { toolSummary(tool.name, tool.argumentsJson) }
    val extra = NanotecTheme.extra
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .clickable { open = !open }.padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (tool.status) {
                ToolCallStatus.RUNNING, ToolCallStatus.PENDING -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                ToolCallStatus.SUCCEEDED -> NIcon(R.drawable.ic_check_circle, tint = extra.success, size = 18.dp)
                ToolCallStatus.FAILED -> NIcon(R.drawable.ic_error, tint = MaterialTheme.colorScheme.error, size = 18.dp)
            }
            NIcon(toolIcon(tool.name), tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 16.dp)
            Text(
                "$title · $detail".trimEnd(' ', '·'),
                style = NanotecText.monoSm, maxLines = 1, modifier = Modifier.weight(1f)
            )
            when {
                tool.status == ToolCallStatus.FAILED -> Text("Error", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                tool.durationMs != null -> Text("${tool.durationMs} ms", style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> Text("Ejecutando", style = NanotecText.monoSm, color = extra.warning)
            }
        }
        if (open) {
            Spacer(Modifier.height(6.dp))
            Text(tool.argumentsJson.take(1200), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
            tool.resultText?.let {
                Spacer(Modifier.height(6.dp))
                Text(it.take(1500), style = NanotecText.monoSm)
            }
        }
    }
}

@Composable
private fun AssistantArticle(item: ChatItemUi.AssistantMsg) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                NIcon(R.drawable.ic_smart_toy, tint = MaterialTheme.colorScheme.primary)
                Text("Nanotec", style = MaterialTheme.typography.titleMedium)
            }
            if (item.timeMs > 0) {
                Text(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(item.timeMs)), style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (item.text.isNotEmpty()) MarkdownText(item.text, modifier = Modifier.fillMaxWidth())
    }
}

/** Cursor de streaming (único indicador continuo junto a los spinners de herramientas). */
@Composable
private fun StreamingIndicator(last: ChatBlock?) {
    val label = if (last is ChatBlock.Tools && last.items.any { it.tool.status == ToolCallStatus.RUNNING }) "Ejecutando herramienta" else "Generando respuesta"
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 0.2f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(600, easing = LinearEasing), RepeatMode.Reverse), label = "alpha"
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.size(width = 6.dp, height = 14.dp).alpha(alpha).background(MaterialTheme.colorScheme.primary))
    }
}

@Composable
private fun Thumbnail(path: String, size: Int) {
    val bitmap = remember(path) {
        runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap()
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)))
    } else {
        Box(Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)), contentAlignment = Alignment.Center) { Text("🖼") }
    }
}

@Composable
private fun PendingChip(a: PendingAttachment, onRemove: () -> Unit) {
    InputChip(
        selected = false,
        onClick = {},
        label = { Text(a.name.take(24), style = NanotecText.monoSm) },
        leadingIcon = {
            if (a.kind == AttachmentKind.IMAGE && a.path != null) Thumbnail(a.path, 20) else NIcon(R.drawable.ic_description, size = 18.dp)
        },
        trailingIcon = {
            NIcon(R.drawable.ic_close, size = 18.dp, modifier = Modifier.clickable(onClick = onRemove), contentDescription = "Quitar adjunto")
        },
        shape = RoundedCornerShape(8.dp)
    )
}

internal fun toolSummary(name: String, argsJson: String): Pair<String, String> {
    val args = runCatching { Json.parseToJsonElement(argsJson).jsonObject }.getOrNull()
    fun arg(key: String) = args?.get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
    return when (name) {
        "read_file" -> "Leer" to arg("path")
        "write_file" -> "Escribir" to arg("path")
        "edit_file" -> "Editar" to arg("path")
        "list_dir" -> "Listar" to arg("path")
        "glob" -> "Glob" to arg("pattern")
        "grep" -> "Buscar" to arg("pattern")
        "shell" -> "Shell" to ("$ " + arg("command"))
        "web_fetch" -> "Web" to arg("url")
        "web_search" -> "Buscar en web" to arg("query")
        "todowrite" -> "Tareas" to "actualizadas"
        "git_status", "git_diff", "git_log", "git_commit", "git_init" -> "Git" to name.removePrefix("git_")
        else -> name to args?.entries?.firstOrNull()?.value?.toString()?.take(60).orEmpty()
    }
}

/** Lista de tareas del agente (herramienta todowrite), arriba de la caja de entrada. */
@Composable
private fun TodoPanel(items: List<ChatItemUi>) {
    var open by rememberSaveable { mutableStateOf(true) }
    val todos = remember(items.size, items.lastOrNull()) {
        val last = items.lastOrNull { it is ChatItemUi.ToolMsg && it.tool.name == "todowrite" } as? ChatItemUi.ToolMsg
        runCatching {
            Json.parseToJsonElement(last?.tool?.argumentsJson ?: "{}").jsonObject["todos"]?.jsonArray?.map {
                val o = it.jsonObject
                o["content"]?.jsonPrimitive?.contentOrNull.orEmpty() to o["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
        }.getOrNull().orEmpty()
    }
    if (todos.isEmpty() || todos.all { it.second == "completed" || it.second == "cancelled" }) return
    val done = todos.count { it.second == "completed" }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surface).clickable { open = !open }.padding(10.dp)
    ) {
        Text("Tareas $done/${todos.size} ${if (open) "▾" else "▸"}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        if (open) todos.forEach { (text, status) ->
            val mark = when (status) { "completed" -> "☑"; "in_progress" -> "▶"; "cancelled" -> "✕"; else -> "☐" }
            Text("$mark $text", style = MaterialTheme.typography.bodySmall,
                color = if (status == "completed") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Selector de modelo como en OpenCode: búsqueda + modelos de los proveedores conectados. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelPickerSheet(modelsVm: ModelsViewModel, onDismiss: () -> Unit, onManage: () -> Unit) {
    val providers by modelsVm.providers.collectAsState()
    val connected by modelsVm.connected.collectAsState()
    val activeId by modelsVm.activeId.collectAsState()
    var query by remember { mutableStateOf("") }
    val q = query.trim().lowercase()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("Buscar modelos") }, modifier = Modifier.fillMaxWidth()
            )
            val shown = providers.filter { it.id in connected }
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp).padding(top = 8.dp)) {
                if (shown.isEmpty()) item {
                    Text("Aún no hay proveedores conectados. Conecta uno para ver sus modelos.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                shown.forEach { provider ->
                    val models = provider.models.filter { q.isEmpty() || it.name.lowercase().contains(q) || it.id.lowercase().contains(q) }
                    if (models.isNotEmpty()) {
                        item(key = "h-${provider.id}") {
                            Text(provider.name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                        }
                        items(models, key = { "${provider.id}::${it.id}" }) { model ->
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    modelsVm.select(provider, model); onDismiss()
                                }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(model.name)
                                    val tags = listOfNotNull(if (model.free) "Gratis" else null, if (model.vision) "Imágenes" else null, if (model.reasoning) "Razonamiento" else null).joinToString(" · ")
                                    if (tags.isNotEmpty()) Text(tags, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (activeId == ModelsViewModel.configId(provider.id, model.id)) Text("✓", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            TextButton(onClick = onManage) { Text("⚙  Gestionar modelos") }
            TextButton(onClick = onManage) { Text("＋  Conectar proveedor") }
        }
    }
}

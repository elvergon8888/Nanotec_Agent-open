package com.nanotec.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.data.SessionStore
import com.nanotec.app.security.authorizeUiAction
import com.nanotec.core.model.ChatMessage
import com.nanotec.core.model.ImageAttachments
import com.nanotec.core.agent.AgentLoop
import com.nanotec.core.agent.AgentLoopEvent
import com.nanotec.core.security.AuditLogSink
import com.nanotec.core.security.AuthorizationGate
import com.nanotec.core.security.SafeErrorSanitizer
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

enum class SessionRunStatus { IDLE, RUNNING, INTERRUPTED, FINISHED }
enum class ToolCallStatus { PENDING, RUNNING, SUCCEEDED, FAILED }

enum class AttachmentKind { IMAGE, TEXT }

/** Adjunto pendiente de enviar: imagen (copiada y reducida en el almacenamiento de la app) o texto de un documento. */
data class PendingAttachment(
    val id: String,
    val name: String,
    val kind: AttachmentKind,
    val path: String? = null,
    val mime: String? = null,
    val text: String? = null
)

data class ToolCallUiItem(
    val callId: String,
    val name: String,
    val argumentsJson: String = "{}",
    val status: ToolCallStatus = ToolCallStatus.PENDING,
    val resultText: String? = null,
    /** Marca de tiempo del inicio y duración, para mostrar la latencia de cada herramienta. */
    val startedAtMs: Long = 0L,
    val durationMs: Long? = null
)

sealed interface ChatItemUi {
    val id: String
    data class UserMsg(override val id: String, val text: String) : ChatItemUi
    data class AssistantMsg(override val id: String, val text: String, val timeMs: Long = 0L) : ChatItemUi
    data class ToolMsg(override val id: String, val tool: ToolCallUiItem) : ChatItemUi
}

data class ChatUiState(
    val sessionId: String = "default",
    val status: SessionRunStatus = SessionRunStatus.IDLE,
    val items: List<ChatItemUi> = emptyList(),
    val errorBanner: String? = null,
    val projectRoot: String? = null,
    /** "build" (puede editar y ejecutar) o "plan" (solo lectura, como el agente Plan de OpenCode). */
    val mode: String = "build",
    val pending: List<PendingAttachment> = emptyList(),
    /** Inicio del turno en curso (indicador del servicio en primer plano) y uso de contexto del último paso. */
    val runStartedAt: Long? = null,
    val contextTokens: Int = 0
)

class ChatViewModel(
    private val agentLoop: AgentLoop,
    private val gate: AuthorizationGate,
    private val auditSink: AuditLogSink,
    private val modelId: String = "claude-sonnet",
    /** Si se indica, el modelo activo se lee de los ajustes en cada mensaje (pantalla Modelos). */
    private val modelIdProvider: (suspend () -> String)? = null,
    /** Carpeta de proyecto elegida (null = carpeta interna de la app). */
    private val projectRootProvider: (suspend () -> String?)? = null,
    /** Sesiones e historial persistentes. */
    private val sessionStore: SessionStore? = null,
    /** Se invoca con true al empezar un turno y false al terminar (servicio en primer plano). */
    private val onRunningChanged: ((Boolean) -> Unit)? = null
) : ViewModel() {

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()
    private var activeJob: Job? = null

    init {
        // Al abrir la app se restaura la última sesión con su historial.
        if (sessionStore != null) {
            viewModelScope.launch {
                val last = runCatching { sessionStore.lastSessionId() }.getOrDefault("default")
                if (_state.value.items.isEmpty()) loadSession(last)
            }
        }
    }

    fun addAttachments(items: List<PendingAttachment>) {
        if (items.isEmpty()) return
        _state.update { it.copy(pending = (it.pending + items).take(MAX_ATTACHMENTS)) }
    }

    fun removeAttachment(id: String) {
        _state.update { st -> st.copy(pending = st.pending.filterNot { it.id == id }) }
    }

    fun showError(message: String) {
        _state.update { it.copy(errorBanner = message) }
    }

    fun dismissError() {
        _state.update { it.copy(errorBanner = null) }
    }

    /** Texto enviado al modelo: lo escrito + documentos como texto + marcadores de imagen. */
    private fun composeMessage(typed: String, attachments: List<PendingAttachment>): String {
        if (attachments.isEmpty()) return typed
        val sb = StringBuilder(typed)
        attachments.filter { it.kind == AttachmentKind.TEXT }.forEach { a ->
            sb.append("\n\n<attached_file name=\"").append(a.name).append("\">\n").append(a.text.orEmpty()).append("\n</attached_file>")
        }
        attachments.filter { it.kind == AttachmentKind.IMAGE && a_ok(it) }.forEach { a ->
            sb.append('\n').append(ImageAttachments.marker(a.path!!, a.mime ?: "image/jpeg"))
        }
        return sb.toString().trim()
    }

    private fun a_ok(a: PendingAttachment) = a.path != null

    fun setMode(mode: String) {
        if (_state.value.status != SessionRunStatus.RUNNING && (mode == "build" || mode == "plan")) {
            _state.update { it.copy(mode = mode) }
        }
    }

    fun setSession(sessionId: String) {
        if (_state.value.status == SessionRunStatus.RUNNING && _state.value.sessionId == sessionId) return
        activeJob?.cancel()
        _state.update { it.copy(sessionId = sessionId, items = emptyList(), status = SessionRunStatus.IDLE, errorBanner = null) }
        if (sessionStore != null) viewModelScope.launch { loadSession(sessionId) }
    }

    private suspend fun loadSession(sessionId: String) {
        val store = sessionStore ?: return
        val history = runCatching { store.history(sessionId) }.getOrDefault(emptyList())
        val root = runCatching { projectRootProvider?.invoke() }.getOrNull()
        runCatching { store.rememberLast(sessionId) }
        _state.update {
            // Si el usuario ya cambió de sesión mientras cargaba, no se pisa.
            if (it.status == SessionRunStatus.RUNNING) it
            else it.copy(sessionId = sessionId, items = historyToItems(history), projectRoot = root)
        }
    }

    private fun historyToItems(messages: List<ChatMessage>): List<ChatItemUi> {
        val out = mutableListOf<ChatItemUi>()
        messages.forEachIndexed { i, m ->
            when (m) {
                is ChatMessage.User -> out.add(ChatItemUi.UserMsg("h$i", m.text))
                is ChatMessage.Assistant -> {
                    val text = m.text
                    if (!text.isNullOrBlank()) out.add(ChatItemUi.AssistantMsg("h$i", text))
                    m.toolCalls.forEach { c ->
                        out.add(ChatItemUi.ToolMsg("tc-${c.id}", ToolCallUiItem(c.id, c.name, c.arguments.toString(), ToolCallStatus.SUCCEEDED, null)))
                    }
                }
                is ChatMessage.ToolResult -> {
                    val idx = out.indexOfFirst { it is ChatItemUi.ToolMsg && it.tool.callId == m.toolCallId }
                    if (idx >= 0) {
                        val cur = out[idx] as ChatItemUi.ToolMsg
                        out[idx] = ChatItemUi.ToolMsg(
                            cur.id,
                            cur.tool.copy(
                                status = if (m.isError) ToolCallStatus.FAILED else ToolCallStatus.SUCCEEDED,
                                resultText = m.content.take(600)
                            )
                        )
                    }
                }
                is ChatMessage.System -> Unit
            }
        }
        return out
    }

    fun sendMessage(text: String, projectId: String? = null, projectRoot: String? = null) {
        val typed = text.trim()
        val attachments = _state.value.pending
        val clean = composeMessage(typed, attachments)
        if (clean.isEmpty() || _state.value.status == SessionRunStatus.RUNNING) return
        val sessionId = _state.value.sessionId

        activeJob = viewModelScope.launch {
            val auth = authorizeUiAction(gate, auditSink, sessionId, "ui:send_message", "session://$sessionId/prompt", "Enviar mensaje")
            if (auth.isFailure) {
                _state.update { it.copy(errorBanner = SafeErrorSanitizer.sanitize(auth.exceptionOrNull()?.message)) }
                return@launch
            }

            val activeModel = runCatching { modelIdProvider?.invoke() }.getOrNull()?.takeIf { it.isNotBlank() } ?: modelId
            val mode = _state.value.mode
            val root = projectRoot ?: runCatching { projectRootProvider?.invoke() }.getOrNull()
            if (root != null && !java.io.File(root).let { it.isDirectory && it.canRead() }) {
                _state.update { it.copy(errorBanner = "La carpeta del proyecto no es accesible: concede acceso a archivos o elige otra en Proyecto.") }
                return@launch
            }
            if (_state.value.items.none { it is ChatItemUi.UserMsg }) {
                runCatching { sessionStore?.autoTitle(sessionId, typed.ifBlank { attachments.firstOrNull()?.name ?: "Adjuntos" }) }
            }
            runCatching { sessionStore?.rememberLast(sessionId) }
            onRunningChanged?.invoke(true)
            _state.update {
                it.copy(
                    status = SessionRunStatus.RUNNING,
                    errorBanner = null,
                    pending = emptyList(),
                    runStartedAt = System.currentTimeMillis(),
                    projectRoot = root,
                    // Ids únicos: con un id fijo, el segundo mensaje hacía crashear LazyColumn (clave duplicada).
                    items = it.items +
                        ChatItemUi.UserMsg("u-${System.nanoTime()}", clean) +
                        ChatItemUi.AssistantMsg("a-${System.nanoTime()}", "", System.currentTimeMillis())
                )
            }

            try {
            agentLoop.runTurn(sessionId, projectId ?: root?.let { "p-" + Integer.toHexString(it.hashCode()) }, root, mode, clean, activeModel, if (mode == "plan") PLAN_ACTIONS else null).collect { ev ->
                when (ev) {
                    is AgentLoopEvent.TextDelta -> appendAssistantText(ev.text)
                    is AgentLoopEvent.ProviderToolObserved -> upsertTool(ev.callId, ev.toolName, ToolCallStatus.SUCCEEDED, "Ejecutado por proveedor")
                    is AgentLoopEvent.LocalToolDispatched -> upsertTool(ev.callId, ev.toolName, ToolCallStatus.RUNNING, null, ev.arguments)
                    is AgentLoopEvent.LocalToolCompleted -> upsertTool(
                        ev.callId, ev.toolName,
                        if (ev.success) ToolCallStatus.SUCCEEDED else ToolCallStatus.FAILED,
                        ev.result ?: if (ev.success) "Completado" else "Error"
                    )
                    is AgentLoopEvent.ContextCompacted -> Unit
                    // Un turno puede tener varios pasos; solo se marca FINISHED al terminar el flujo.
                    is AgentLoopEvent.StepCompleted -> _state.update { it.copy(contextTokens = ev.usage.inputTokens + ev.usage.outputTokens) }
                    is AgentLoopEvent.Failed -> _state.update {
                        it.copy(
                            status = SessionRunStatus.IDLE,
                            errorBanner = SafeErrorSanitizer.sanitize(ev.safeMessage),
                            items = it.items.dropLastWhile { item -> item is ChatItemUi.AssistantMsg && item.text.isEmpty() }
                        )
                    }
                }
            }
            _state.update { if (it.status == SessionRunStatus.RUNNING) it.copy(status = SessionRunStatus.FINISHED) else it }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(status = SessionRunStatus.IDLE, errorBanner = SafeErrorSanitizer.sanitize(e.message))
                }
            } finally {
                _state.update { it.copy(runStartedAt = null) }
                onRunningChanged?.invoke(false)
            }
        }
    }

    fun stopSession() {
        activeJob?.cancel()
        _state.update { it.copy(status = SessionRunStatus.INTERRUPTED) }
    }

    private fun appendAssistantText(delta: String) {
        _state.update { st ->
            val list = st.items.toMutableList()
            val last = list.lastOrNull()
            if (last is ChatItemUi.AssistantMsg) {
                list[list.lastIndex] = last.copy(text = last.text + delta)
            } else {
                // Tras una tarjeta de herramienta el texto continúa en una burbuja nueva.
                list.add(ChatItemUi.AssistantMsg("a-${System.nanoTime()}", delta, System.currentTimeMillis()))
            }
            st.copy(items = list)
        }
    }

    private fun upsertTool(callId: String, name: String, status: ToolCallStatus, result: String?, args: String? = null) {
        _state.update { st ->
            val list = st.items.toMutableList()
            val idx = list.indexOfFirst { it is ChatItemUi.ToolMsg && it.tool.callId == callId }
            if (idx >= 0) {
                val cur = (list[idx] as ChatItemUi.ToolMsg).tool
                val finished = status != ToolCallStatus.RUNNING && status != ToolCallStatus.PENDING
                val duration = if (finished && cur.durationMs == null && cur.startedAtMs > 0) System.currentTimeMillis() - cur.startedAtMs else cur.durationMs
                list[idx] = ChatItemUi.ToolMsg((list[idx] as ChatItemUi.ToolMsg).id, cur.copy(status = status, resultText = result ?: cur.resultText, argumentsJson = args ?: cur.argumentsJson, durationMs = duration))
            } else {
                list.add(ChatItemUi.ToolMsg("tc-$callId", ToolCallUiItem(callId, name, args ?: "{}", status, result, System.currentTimeMillis())))
            }
            st.copy(items = list)
        }
    }
}

private const val MAX_ATTACHMENTS = 8

private val PLAN_ACTIONS = setOf("fs:read", "git:read", "net:fetch", "net:search", "todo:write")

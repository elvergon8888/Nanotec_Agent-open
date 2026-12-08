package com.nanotec.core.tools

import com.nanotec.core.security.AuthorizationToken
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

data class TodoItem(val content: String, val status: String)

/** Lista de tareas por sesión (el plan de trabajo del agente), como la herramienta todowrite de OpenCode. */
object TodoStore {
    private val lists = ConcurrentHashMap<String, List<TodoItem>>()
    fun get(sessionId: String): List<TodoItem> = lists[sessionId].orEmpty()
    fun set(sessionId: String, items: List<TodoItem>) { lists[sessionId] = items }
    fun clear(sessionId: String) { lists.remove(sessionId) }
}

class TodoWriteTool : NanotecTool {
    override val name = "todowrite"
    override val description = "Create and update the todo list for the current session; the user sees it as your working plan. " +
        "Use it proactively when a task has 3 or more distinct steps, or when the user gives several tasks. Skip it for a " +
        "single simple task or a purely conversational request. Send the FULL list on every call (it replaces the previous " +
        "one). Mark an item in_progress when you start it and completed as soon as it is actually done. " +
        "Statuses: pending, in_progress, completed, cancelled."
    override val actionName = "todo:write"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("todos") {
                put("type", "array")
                put("description", "The complete todo list")
                putJsonObject("items") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("content") { put("type", "string"); put("description", "Brief description of the task") }
                        putJsonObject("status") { put("type", "string"); put("description", "pending | in_progress | completed | cancelled") }
                    }
                    putJsonArray("required") { add("content"); add("status") }
                }
            }
        }
        putJsonArray("required") { add("todos") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val target = "todo://${ctx.sessionId}"
        return CanonicalToolResources(listOf(target), CorePathGuard.hashTargets(listOf(target)), "Actualizar lista de tareas")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String {
        ctx.gate.verifyAndConsume(token, actionName, listOf("todo://${ctx.sessionId}")).getOrThrow()
        val valid = setOf("pending", "in_progress", "completed", "cancelled")
        val items = (input["todos"] as? JsonArray ?: throw IllegalArgumentException("Falta todos")).map { element ->
            val o = element.jsonObject
            val status = o["status"]?.jsonPrimitive?.contentOrNull ?: "pending"
            require(status in valid) { "Estado inválido: $status" }
            TodoItem(o["content"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { throw IllegalArgumentException("Tarea sin content") }, status)
        }
        TodoStore.set(ctx.sessionId, items)
        val done = items.count { it.status == "completed" }
        return "Todo list updated ($done/${items.size} completed):\n" + items.joinToString("\n") {
            val mark = when (it.status) { "completed" -> "[x]"; "in_progress" -> "[~]"; "cancelled" -> "[-]"; else -> "[ ]" }
            "$mark ${it.content}"
        }
    }
}

package com.nanotec.app.mcp

import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.security.NioCompat
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Resultado de cargar la configuración: distingue "no existe" de "dañado" y de "no se pudo leer". */
sealed interface McpLoadResult {
    data class Loaded(val entries: List<McpServerEntry>) : McpLoadResult
    /** Primera ejecución: no hay archivo todavía. No es un error. */
    data object Missing : McpLoadResult
    /** El contenido era inválido; se apartó una copia en [quarantinedAs] y se empieza vacío. */
    data class Corrupt(val quarantinedAs: String?, val reason: String) : McpLoadResult
    /** Fallo de lectura (permisos, E/S). NO se debe sobrescribir el archivo existente. */
    data class ReadError(val reason: String) : McpLoadResult
}

/**
 * Persistencia de la configuración de servidores MCP. Sin secretos (los tokens viven en el
 * SecretVault). Escritura temporal + reemplazo atómico en el mismo directorio, permisos de
 * propietario, y errores visibles: [save] lanza IOException si no pudo guardar.
 */
class McpServerStore(private val file: File, private val clockMs: () -> Long = { System.currentTimeMillis() }) {

    fun load(): McpLoadResult {
        if (!file.exists()) return McpLoadResult.Missing
        val text = try {
            NioCompat.readUtf8(file.toPath(), MAX_BYTES)
        } catch (e: java.nio.charset.CharacterCodingException) {
            return quarantine("el archivo no es UTF-8 válido")
        } catch (e: IOException) {
            return McpLoadResult.ReadError(e.message ?: "error de lectura")
        }
        return try {
            McpLoadResult.Loaded(parse(text))
        } catch (e: Exception) {
            quarantine(e.message ?: "formato inválido")
        }
    }

    @Throws(IOException::class)
    fun save(entries: List<McpServerEntry>) {
        val parent = file.absoluteFile.parentFile ?: throw IOException("Sin directorio padre")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("No se pudo crear el directorio de configuración")
        val temporary = File(parent, file.name + ".tmp." + UUID.randomUUID())
        try {
            NioCompat.writeUtf8(
                temporary.toPath(), serialize(entries),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
            )
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            file.setReadable(false, false); file.setWritable(false, false)
            file.setReadable(true, true); file.setWritable(true, true)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun quarantine(reason: String): McpLoadResult {
        val target = File(file.absoluteFile.parentFile, file.name + ".corrupt-" + clockMs())
        val moved = runCatching { Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }.isSuccess
        return McpLoadResult.Corrupt(if (moved) target.name else null, reason)
    }

    private fun parse(text: String): List<McpServerEntry> =
        Json.parseToJsonElement(text).jsonArray.map { e ->
            val o = e.jsonObject
            McpServerEntry(
                name = o["name"]!!.jsonPrimitive.content,
                url = o["url"]!!.jsonPrimitive.content,
                transport = runCatching { McpTransportType.valueOf(o["transport"]!!.jsonPrimitive.content) }
                    .getOrDefault(McpTransportType.HTTP_STREAMABLE),
                allowLocalNetwork = o["allowLocalNetwork"]?.jsonPrimitive?.booleanOrNull ?: false,
                autoApprove = o["autoApprove"]?.jsonPrimitive?.booleanOrNull ?: false,
                enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            )
        }

    private fun serialize(entries: List<McpServerEntry>): String = buildJsonArray {
        entries.forEach { s ->
            add(buildJsonObject {
                put("name", s.name); put("url", s.url); put("transport", s.transport.name)
                put("allowLocalNetwork", s.allowLocalNetwork); put("autoApprove", s.autoApprove)
                put("enabled", s.enabled)
            })
        }
    }.toString()

    private companion object {
        const val MAX_BYTES = 1L * 1024 * 1024
    }
}

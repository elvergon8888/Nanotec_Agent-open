package com.nanotec.core.security

object SafeErrorSanitizer {
    private val patterns = listOf(
        Regex("sk-[A-Za-z0-9_\\-]{16,}"),
        Regex("nvapi-[A-Za-z0-9_\\-]{16,}"),
        Regex("AIza[A-Za-z0-9_\\-]{20,}"),
        Regex("Bearer\\s+[A-Za-z0-9._\\-]{12,}", RegexOption.IGNORE_CASE),
        Regex("""/data/(user|data)/[0-9]+/[^\s"']+""")
    )

    fun sanitize(raw: String?): String {
        if (raw.isNullOrBlank()) return "Error de operación"
        var output = raw.lineSequence().firstOrNull().orEmpty().take(MAX_MESSAGE_LENGTH)
        patterns.forEach { pattern -> output = pattern.replace(output, "[REDACTED]") }
        return output
    }

    /**
     * Mensaje genérico para el usuario/agente (sin rutas ni detalles internos), pero conservando la
     * causa técnica en `cause` para el diagnóstico interno (NA-003).
     */
    fun unexpectedFileFailure(cause: Throwable? = null): SecurityException =
        SecurityException("No se pudo completar la operación de archivo", cause)

    /** Mensajes seguros y útiles para los fallos de E/S previsibles; null si no es uno de ellos. */
    fun knownFileFailure(e: Throwable): String? = when {
        e is java.nio.charset.CharacterCodingException -> "El archivo no es UTF-8 válido; no se modificó."
        e is java.nio.file.NoSuchFileException -> "El archivo no existe."
        e is java.nio.file.AccessDeniedException -> "Sin permiso de acceso al archivo."
        e is java.io.IOException && e.message?.startsWith("Archivo demasiado grande") == true -> e.message
        else -> null
    }

    private const val MAX_MESSAGE_LENGTH = 300
}

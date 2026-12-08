package com.nanotec.core.model

import java.io.File
import java.util.Base64

data class ImageRef(val path: String, val mime: String)

/**
 * Las imágenes adjuntas viajan dentro del texto del mensaje de usuario como marcadores
 * `[[img:/ruta/absoluta|image/jpeg]]`. Así se persisten con el historial sin cambiar el esquema de
 * la base de datos, y cada cliente de proveedor los convierte al formato multimodal propio.
 */
object ImageAttachments {
    private val marker = Regex("""\[\[img:([^|\]]+)\|([^\]]+)]]""")
    private const val MAX_BYTES = 8 * 1024 * 1024

    fun marker(path: String, mime: String) = "[[img:$path|$mime]]"

    /** Separa el texto visible de las imágenes referenciadas. */
    fun split(text: String): Pair<String, List<ImageRef>> {
        val refs = marker.findAll(text).map { ImageRef(it.groupValues[1], it.groupValues[2]) }.toList()
        if (refs.isEmpty()) return text to emptyList()
        return text.replace(marker, "").trim() to refs
    }

    /** Lee la imagen en base64; null si ya no existe o excede el límite. */
    fun base64(ref: ImageRef): String? {
        val file = File(ref.path)
        if (!file.isFile || file.length() > MAX_BYTES) return null
        return Base64.getEncoder().encodeToString(file.readBytes())
    }
}

package com.nanotec.core.security

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Sustitutos de APIs Java NIO añadidas después de Java 8 que NO existen en el runtime de Android 10
 * (API 29): Files.readString, Files.writeString y Path.of (Java 11). Compilar con Java 17 no
 * garantiza que estén en el dispositivo; el desugaring tampoco las cubre, así que se evitan.
 *
 * La semántica se conserva:
 *  - [readUtf8] falla con CharacterCodingException ante UTF-8 inválido, igual que Files.readString
 *    (decodificar con String(bytes) reemplazaría bytes inválidos por U+FFFD y corrompería en
 *    silencio un archivo no-UTF-8 al reescribirlo).
 *  - [writeUtf8] sin opciones usa CREATE, TRUNCATE_EXISTING y WRITE, igual que Files.writeString.
 *  - [pathOf] equivale a Path.of.
 */
object NioCompat {
    fun pathOf(first: String, vararg more: String): Path = Paths.get(first, *more)

    /**
     * Lee un archivo completo como UTF-8 estricto. [maxBytes] mantiene el límite de tamaño:
     * se comprueba ANTES de leer, para no cargar en memoria un archivo enorme.
     */
    @Throws(IOException::class)
    fun readUtf8(path: Path, maxBytes: Long = Long.MAX_VALUE): String {
        val size = Files.size(path)
        if (size > maxBytes) throw IOException("Archivo demasiado grande ($size bytes; máximo $maxBytes)")
        return decodeUtf8Strict(Files.readAllBytes(path))
    }

    @Throws(IOException::class)
    fun writeUtf8(path: Path, text: CharSequence, vararg options: OpenOption): Path =
        Files.write(path, text.toString().toByteArray(Charsets.UTF_8), *options)

    @Throws(CharacterCodingException::class)
    fun decodeUtf8Strict(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
}

package com.nanotec.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

class NioCompatTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `escritura y lectura UTF-8 conservan acentos emoji y saltos de linea`() {
        val file = temp.newFile("a.txt").toPath()
        val text = "áéíóú ñ 日本語 🚀\r\nlínea2\nlínea3\r\n"
        NioCompat.writeUtf8(file, text)
        assertEquals(text, NioCompat.readUtf8(file))
        assertEquals(text, String(Files.readAllBytes(file), Charsets.UTF_8))
    }

    @Test
    fun `lectura falla con UTF-8 invalido igual que Files readString`() {
        val file = temp.newFile("latin1.txt").toPath()
        Files.write(file, byteArrayOf(0x63, 0x61, 0x66, 0xE9.toByte())) // "café" en Latin-1
        try {
            NioCompat.readUtf8(file)
            fail("debía lanzar CharacterCodingException")
        } catch (e: CharacterCodingException) {
            // esperado: no se reemplaza en silencio por U+FFFD
        }
    }

    @Test
    fun `sin opciones sobrescribe y con CREATE_NEW falla si existe`() {
        val file = temp.newFile("b.txt").toPath()
        NioCompat.writeUtf8(file, "uno")
        NioCompat.writeUtf8(file, "dos")
        assertEquals("dos", NioCompat.readUtf8(file))
        try {
            NioCompat.writeUtf8(file, "tres", StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            fail("CREATE_NEW debía fallar")
        } catch (e: java.nio.file.FileAlreadyExistsException) {
            assertEquals("dos", NioCompat.readUtf8(file))
        }
    }

    @Test
    fun `limite de tamano se comprueba antes de leer`() {
        val file = temp.newFile("big.txt").toPath()
        NioCompat.writeUtf8(file, "x".repeat(1000))
        try {
            NioCompat.readUtf8(file, maxBytes = 999)
            fail("debía rechazar por tamaño")
        } catch (e: IOException) {
            assertTrue(e.message!!.startsWith("Archivo demasiado grande"))
        }
        assertEquals(1000, NioCompat.readUtf8(file, maxBytes = 1000).length)
    }

    @Test
    fun `pathOf equivale a Path of`() {
        val p = NioCompat.pathOf("a", "b", "c.txt")
        assertEquals(java.nio.file.Paths.get("a", "b", "c.txt"), p)
        assertFalse(p.isAbsolute)
    }
}

package com.nanotec.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {
    @Test
    fun `parsea titulos listas y bloques de codigo`() {
        val blocks = parseMarkdown("# Hola\n\ntexto **negrita**\n\n- uno\n- dos\n\n```kotlin\nval x = 1\n```")
        assertTrue(blocks[0] is MdBlock.Heading)
        assertTrue(blocks[1] is MdBlock.Para)
        assertEquals(2, blocks.count { it is MdBlock.Item })
        val code = blocks.filterIsInstance<MdBlock.Code>().single()
        assertEquals("kotlin", code.lang)
        assertEquals("val x = 1", code.code)
    }

    @Test
    fun `un bloque de codigo sin cerrar se conserva durante el streaming`() {
        val code = parseMarkdown("```\nabc").filterIsInstance<MdBlock.Code>().single()
        assertEquals("abc", code.code)
    }
}

package com.nanotec.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SystemPromptBuilderTest {
    @Test
    fun `plan agrega modo solo lectura y build no`() {
        assertTrue(SystemPromptBuilder.build("plan", null).contains("Plan mode"))
        assertFalse(SystemPromptBuilder.build("build", null).contains("Plan mode"))
    }

    @Test
    fun `incluye AGENTS md del proyecto`() {
        val dir = Files.createTempDirectory("proj").toFile()
        try {
            dir.resolve("AGENTS.md").writeText("Usa tabs")
            val prompt = SystemPromptBuilder.build("build", dir.path)
            assertTrue(prompt.contains("Usa tabs"))
            assertTrue(prompt.contains(dir.path))
        } finally { dir.deleteRecursively() }
    }
}

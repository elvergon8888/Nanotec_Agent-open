package com.nanotec.core.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class GitEngineTest {
    private fun field(json: String, name: String) =
        Json.parseToJsonElement(json).jsonObject[name]!!.jsonPrimitive.content

    @Test
    fun `init status commit y log funcionan sin binario git`() {
        val root = Files.createTempDirectory("nanotec-git").toFile()
        try {
            assertEquals("0", field(GitEngine.init(root), "exit_code"))
            root.resolve("a.txt").writeText("hola")
            assertTrue(field(GitEngine.status(root), "stdout").contains("?? a.txt"))

            assertEquals("0", field(GitEngine.commit(root, "primer commit"), "exit_code"))
            assertTrue(field(GitEngine.status(root), "stdout").lines().none { it.endsWith("a.txt") })
            assertTrue(field(GitEngine.log(root, 5), "stdout").contains("primer commit"))

            root.resolve("a.txt").writeText("hola mundo")
            assertTrue(field(GitEngine.diff(root), "stdout").contains("+hola mundo"))

            // árbol limpio => no hay commit vacío
            GitEngine.commit(root, "segundo")
            assertEquals("1", field(GitEngine.commit(root, "vacío"), "exit_code"))
        } finally {
            root.deleteRecursively()
        }
    }
}

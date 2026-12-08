package com.nanotec.core.security

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class OpenAccessTest {
    @Test
    fun `modo abierto permite rutas absolutas y salir del proyecto`() {
        val root = Files.createTempDirectory("nanotec-root").toFile()
        val outside = Files.createTempDirectory("nanotec-outside")
        AccessPolicy.openAccess = true
        try {
            val abs = PathGuard.resolveSafePath(outside.resolve("a.txt").toString(), root)
            assertEquals(outside.resolve("a.txt").normalize(), abs)
            val up = PathGuard.resolveSafePath("../x.txt", root)
            assertEquals(root.toPath().toAbsolutePath().parent.resolve("x.txt").normalize(), up)
        } finally {
            AccessPolicy.openAccess = false
            root.deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun `por defecto sigue confinado`() {
        val root = Files.createTempDirectory("nanotec-root").toFile()
        try {
            val result = runCatching { PathGuard.resolveSafePath("../x.txt", root) }
            assertTrue(result.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `politicas abiertas permiten shell y dispositivo y lo desconocido`() = runBlocking {
        val store = DefaultsRuleStore(
            InMemoryRuleStore(),
            defaults = DefaultsRuleStore.OPEN_POLICIES,
            prefixDefaults = DefaultsRuleStore.OPEN_PREFIX_POLICIES,
            fallback = PolicyEffect.ALLOW
        )
        listOf("shell:exec", "mcp:call", "device:camera", "accion:inventada").forEach {
            assertEquals(PolicyEffect.ALLOW, store.findActiveRulesForAction(it, 0L).single().policy)
        }
    }
}

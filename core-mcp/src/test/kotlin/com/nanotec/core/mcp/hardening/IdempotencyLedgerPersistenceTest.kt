package com.nanotec.core.mcp.hardening

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class IdempotencyLedgerPersistenceTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `estados se persisten y se recuperan tras reiniciar`() = runTest {
        val path = temp.root.toPath().resolve("ledger/ledger.json")
        val first = IdempotencyLedger(storagePath = path)
        assertNull(first.acquireOrGet("k1"))
        first.markTransmitted("k1")
        assertNull(first.acquireOrGet("k2"))
        first.markSucceeded("k2", """{"ok":true}""")

        val restarted = IdempotencyLedger(storagePath = path)
        assertEquals(IdempotencyState.TransmittedAmbiguous, restarted.acquireOrGet("k1"))
        assertEquals(IdempotencyState.Succeeded("""{"ok":true}"""), restarted.acquireOrGet("k2"))
        assertNull(restarted.loadWarning)
    }

    @Test
    fun `archivo corrupto se aparta con aviso y el ledger sigue funcionando`() = runTest {
        val path = temp.root.toPath().resolve("ledger.json")
        Files.write(path, "{esto no es json".toByteArray())
        val ledger = IdempotencyLedger(storagePath = path)

        assertNull(ledger.acquireOrGet("nuevo"))
        assertNotNull(ledger.loadWarning)
        val quarantined = temp.root.listFiles { f -> f.name.startsWith("ledger.json.corrupt-") }
        assertEquals(1, quarantined?.size)
        assertEquals("{esto no es json", quarantined!![0].readText())

        val restarted = IdempotencyLedger(storagePath = path)
        assertEquals(IdempotencyState.PendingPreSend, restarted.acquireOrGet("nuevo"))
    }

    @Test
    fun `fallo de lectura no descarta ni sobrescribe el registro`() = runTest {
        // Un directorio donde se espera el archivo: existe pero no se puede leer como archivo.
        val path = temp.newFolder("ledger-dir").toPath()
        val ledger = IdempotencyLedger(storagePath = path)
        try {
            ledger.acquireOrGet("k")
            fail("debía propagar el error de lectura")
        } catch (e: IOException) {
            assertTrue(Files.isDirectory(path))
        }
    }

    @Test
    fun `si no se puede persistir no se deja una entrada fantasma`() = runTest {
        val blocker = temp.newFile("no-es-directorio")
        val ledger = IdempotencyLedger(storagePath = blocker.toPath().resolve("sub/ledger.json"))
        try {
            ledger.acquireOrGet("k")
            fail("debía fallar al persistir")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("idempotencia"))
        }
        assertEquals(0, ledger.entryCountForTest())
    }

    @Test
    fun `no quedan temporales tras persistir`() = runTest {
        val dir = temp.newFolder("ledger-clean")
        val ledger = IdempotencyLedger(storagePath = dir.toPath().resolve("l.json"))
        repeat(5) { ledger.acquireOrGet("k$it") }
        assertTrue(dir.listFiles()!!.none { it.name.contains(".tmp.") })
    }
}

package com.nanotec.core.security

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultsRuleStoreTest {
    private val store = DefaultsRuleStore(InMemoryRuleStore())

    @Test
    fun `acciones comunes se permiten sin reglas guardadas`() = runBlocking {
        listOf("ui:send_message", "fs:read", "provider:write", "settings:write").forEach {
            assertEquals(PolicyEffect.ALLOW, store.findActiveRulesForAction(it, 0L).single().policy)
        }
    }

    @Test
    fun `shell y dispositivo piden confirmacion y lo desconocido falla cerrado`() = runBlocking {
        assertEquals(PolicyEffect.ASK, store.findActiveRulesForAction("shell:exec", 0L).single().policy)
        assertEquals(PolicyEffect.ASK, store.findActiveRulesForAction("device:camera", 0L).single().policy)
        assertTrue(store.findActiveRulesForAction("accion:inventada", 0L).isEmpty())
    }
}

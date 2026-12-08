package com.nanotec.core.security

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WriteAndEditVerticalTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class MemoryAudit : AuditLogSink {
        val events = mutableListOf<AuditRecord>()
        override suspend fun append(record: AuditRecord) { events.add(record) }
    }

    private fun request(targetPath: String) = AuthorizationRequest(
        sessionId = "s1",
        projectId = "p1",
        agentProfile = "build",
        action = "fs:write",
        canonicalResources = listOf(targetPath),
        resourceHashSha256 = StrictAuthorizationGate.sha256Resources(listOf(targetPath)),
        previewSummary = "write target"
    )

    private fun rule(
        targetPath: String,
        policy: PolicyEffect = PolicyEffect.ALLOW,
        scope: RuleScope = RuleScope.PROJECT,
        id: String = "r1"
    ) = StoredPermissionRule(id, scope, if (scope == RuleScope.GLOBAL || scope == RuleScope.MANAGED_ADMIN) null else "p1", "fs:write", targetPath, policy, 1L, null)

    private fun gate(
        rules: RuleStore,
        audit: AuditLogSink = MemoryAudit(),
        prompt: UserPromptBridge = UserPromptBridge { PolicyEffect.DENY },
        clock: () -> Long = { System.currentTimeMillis() }
    ) = StrictAuthorizationGate(rules, audit, prompt, { _, _ -> true }, clock)

    @Test
    fun `write edit backup and single use token`() = runTest {
        val root = temp.newFolder("repo")
        val targetPath = PathGuard.resolveSafePath("src/App.kt", root).toString()
        val rules = InMemoryRuleStore().apply { upsertRule(rule(targetPath)) }
        val gate = gate(rules)
        val writer = WriteService(gate)
        val editor = EditService(gate)
        val request = request(targetPath)

        val first = gate.authorize(request) as AuthorizationDecision.Approved
        assertTrue(writer.write(root, "src/App.kt", "val x = 1", first.token).isSuccess)
        assertEquals("val x = 1", File(targetPath).readText())

        assertTrue(writer.write(root, "src/App.kt", "val x = 99", first.token).isFailure)
        assertEquals("val x = 1", File(targetPath).readText())

        val second = gate.authorize(request) as AuthorizationDecision.Approved
        assertTrue(editor.edit(root, "src/App.kt", "val x = 1", "val x = 2", second.token).isSuccess)
        assertEquals("val x = 2", File(targetPath).readText())
        assertEquals("val x = 1", File(File(targetPath).parentFile, ".App.kt.nanotec.bak").readText())
    }

    @Test
    fun `external rule mutation invalidates pending token`() = runTest {
        val root = temp.newFolder("repo2")
        val targetPath = PathGuard.resolveSafePath("a.txt", root).toString()
        val rules = InMemoryRuleStore().apply { upsertRule(rule(targetPath)) }
        val gate = gate(rules)
        val decision = gate.authorize(request(targetPath)) as AuthorizationDecision.Approved

        rules.upsertRule(rule("*", PolicyEffect.DENY, RuleScope.MANAGED_ADMIN, "admin-deny"))

        assertTrue(WriteService(gate).write(root, "a.txt", "blocked", decision.token).isFailure)
        assertFalse(File(targetPath).exists())
    }

    @Test
    fun `persisted session approval uses the new revision and does not prompt twice`() = runTest {
        val root = temp.newFolder("repo3")
        val targetPath = PathGuard.resolveSafePath("session.txt", root).toString()
        val rules = InMemoryRuleStore().apply { upsertRule(rule(targetPath, PolicyEffect.ASK)) }
        var prompts = 0
        val gate = gate(rules, prompt = {
            prompts++
            PolicyEffect.ALLOW_SESSION
        })
        val writer = WriteService(gate)
        val request = request(targetPath)

        val first = gate.authorize(request) as AuthorizationDecision.Approved
        assertTrue(writer.write(root, "session.txt", "one", first.token).isSuccess)
        val second = gate.authorize(request) as AuthorizationDecision.Approved
        assertTrue(writer.write(root, "session.txt", "two", second.token).isSuccess)
        assertEquals(1, prompts)
        assertEquals("two", File(targetPath).readText())
    }

    @Test
    fun `deny wins over managed allow and wildcard patterns match`() = runTest {
        val root = temp.newFolder("repo4")
        val targetPath = PathGuard.resolveSafePath("src/App.kt", root).toString()
        val wildcard = File(root, "src").absolutePath + File.separator + "*"
        val allowed = InMemoryRuleStore().apply { upsertRule(rule(wildcard)) }
        val approved = gate(allowed).authorize(request(targetPath))
        assertTrue(approved is AuthorizationDecision.Approved)

        val denied = InMemoryRuleStore().apply {
            upsertRule(rule(targetPath, PolicyEffect.ALLOW, RuleScope.MANAGED_ADMIN, "admin-allow"))
            upsertRule(rule("*", PolicyEffect.DENY, RuleScope.GLOBAL, "global-deny"))
        }
        assertTrue(gate(denied).authorize(request(targetPath)) is AuthorizationDecision.Denied)
    }

    @Test
    fun `resource hash must match canonical resources`() = runTest {
        val root = temp.newFolder("repo5")
        val targetPath = PathGuard.resolveSafePath("hash.txt", root).toString()
        val rules = InMemoryRuleStore().apply { upsertRule(rule(targetPath)) }
        val malformed = request(targetPath).copy(resourceHashSha256 = "00")
        assertTrue(gate(rules).authorize(malformed) is AuthorizationDecision.Denied)
    }

    @Test
    fun `token expires at the thirty second boundary`() = runTest {
        val root = temp.newFolder("repo6")
        val targetPath = PathGuard.resolveSafePath("expiry.txt", root).toString()
        val rules = InMemoryRuleStore().apply { upsertRule(rule(targetPath)) }
        var now = 1_000L
        val gate = gate(rules, clock = { now })
        val decision = gate.authorize(request(targetPath)) as AuthorizationDecision.Approved
        now += 30_000L
        assertTrue(WriteService(gate).write(root, "expiry.txt", "late", decision.token).isFailure)
        assertFalse(File(targetPath).exists())
    }

    @Test
    fun `symlink path components are rejected`() {
        val root = temp.newFolder("repo7")
        val outside = temp.newFolder("outside")
        Files.createSymbolicLink(root.toPath().resolve("linked"), outside.toPath())
        assertThrows(SecurityException::class.java) {
            PathGuard.resolveSafePath("linked/secret.txt", root)
        }
    }
}

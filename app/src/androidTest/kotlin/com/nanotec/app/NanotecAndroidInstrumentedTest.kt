package com.nanotec.app

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nanotec.app.data.local.DataStoreSettingsRepository
import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.memory.vault.KeystoreSecretVault
import com.nanotec.core.security.*
import com.nanotec.core.tools.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class NanotecAndroidInstrumentedTest {

    @Test
    fun runsAutonomouslyWithoutTermuxOnAndroidApi29Plus() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)

        val termuxInstalled = runCatching {
            context.packageManager.getPackageInfo("com.termux", 0)
        }.isSuccess
        val sandboxRoot = File(context.filesDir, "nanotec_test_ws").apply { mkdirs() }
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("w1", RuleScope.PROJECT, "p1", "fs:write", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("r1", RuleScope.PROJECT, "p1", "fs:read", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val gate = StrictAuthorizationGate(rules, AuditLogSink {}, { PolicyEffect.DENY }, { _, _ -> true })
        val reg = ToolRegistry().apply { registerAll(WriteFileTool(), ReadFileTool()) }
        val ctx = ToolContext(
            sessionId = "android-s1",
            projectId = "p1",
            projectRoot = sandboxRoot,
            agentProfile = "build",
            gate = gate,
            auditSink = AuditLogSink {},
            httpClient = OkHttpClient(),
            mcpClient = com.nanotec.core.mcp.hardening.HardenedMcpClient(gate, AuditLogSink {}, { throw NotImplementedError() }),
            deviceBridge = object : DeviceBridge {
                override suspend fun info() = buildJsonObject { put("termux", termuxInstalled) }
                override suspend fun battery() = buildJsonObject {}
                override suspend fun wifi() = buildJsonObject {}
                override suspend fun bluetooth() = buildJsonObject {}
                override suspend fun location() = buildJsonObject {}
                override suspend fun camera() = buildJsonObject {}
                override suspend fun microphone() = buildJsonObject {}
                override suspend fun storage() = buildJsonObject {}
                override suspend fun sensors() = buildJsonObject {}
                override suspend fun notifications() = buildJsonObject {}
                override suspend fun apps() = buildJsonObject {}
                override suspend fun contacts() = buildJsonObject {}
                override suspend fun calendar() = buildJsonObject {}
                override suspend fun sms() = buildJsonObject {}
                override suspend fun callLog() = buildJsonObject {}
            },
            runtimePermissions = AndroidRuntimePermissionPort { true },
            webSearchBackend = WebSearchBackend { _, _, _ -> "{}" }
        )

        val w = reg.execute("write_file", buildJsonObject { put("path", "hello.txt"); put("content", "android10") }, ctx)
        val r = reg.execute("read_file", buildJsonObject { put("path", "hello.txt") }, ctx)
        assertTrue(w is ToolResult.Success)
        assertTrue((r as ToolResult.Success).dataJson.contains("android10"))
    }

    @Test
    fun dataStoreAndKeystoreVaultPersistAcrossReadsOnAndroid() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settingsRepo = DataStoreSettingsRepository(context)
        settingsRepo.updateTheme(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, settingsRepo.settings.first().themeMode)

        val vault = KeystoreSecretVault(context)
        vault.putProviderApiKey("OPENAI_COMPATIBLE", "sk-android-test-999")
        assertEquals("sk-android-test-999", vault.getProviderApiKey("OPENAI_COMPATIBLE"))
        vault.deleteProviderApiKey("OPENAI_COMPATIBLE")
    }
}

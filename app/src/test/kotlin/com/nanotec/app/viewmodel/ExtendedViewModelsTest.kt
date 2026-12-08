package com.nanotec.app.viewmodel

import com.nanotec.app.domain.*
import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.model.ProviderKind
import com.nanotec.core.security.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExtendedViewModelsTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun allowAllGate(rules: RuleStore = InMemoryRuleStore()) =
        StrictAuthorizationGate(rules, AuditLogSink {}, { PolicyEffect.ALLOW }, { _, _ -> true })

    @Test
    fun `AgentStatusViewModel expone snapshot de estado del motor`() = runTest {
        val snap = AgentStatusSnapshot("RUNNING", "claude-sonnet", ProviderKind.ANTHROPIC, 1200, 200000, 800, 400, null)
        val vm = AgentStatusViewModel(ObserveAgentStatusUseCase(object : AgentStatusRepository {
            override fun observeStatus() = flowOf(snap)
        }))
        val job = backgroundScope.launch(dispatcher) { vm.status.collect() }
        assertEquals("RUNNING", vm.status.value?.engineState)
        job.cancel()
    }

    @Test
    fun `MemoryViewModel guarda, filtra y elimina entradas pasando por AuthorizationGate`() = runTest {
        val backing = MutableStateFlow<List<MemoryEntryUi>>(emptyList())
        val repo = object : MemoryKnowledgeRepository {
            override fun observeEntries(query: String) = backing.map { l -> l.filter { it.title.contains(query, true) } }
            override suspend fun upsertEntry(entry: MemoryEntryUi) { backing.update { it + entry } }
            override suspend fun deleteEntry(id: String) { backing.update { l -> l.filterNot { it.id == id } } }
        }
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("m1", RuleScope.GLOBAL, null, "memory:write", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("m2", RuleScope.GLOBAL, null, "memory:delete", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val vm = MemoryViewModel(ManageMemoryUseCase(repo, allowAllGate(rules), AuditLogSink {}))
        val job = backgroundScope.launch(dispatcher) { vm.entries.collect() }

        vm.saveEntry(MemoryEntryUi("e1", "PROJECT", "Regla Kotlin", "Usar Coroutines", 1L))
        assertEquals(1, vm.entries.value.size)
        vm.deleteEntry("e1")
        assertEquals(0, vm.entries.value.size)
        job.cancel()
    }

    @Test
    fun `ToolsPermissionsViewModel lista herramientas y gestiona reglas`() = runTest {
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("p1", RuleScope.GLOBAL, null, "policy:write", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val vm = ToolsPermissionsViewModel(
            ManageToolsPermissionsUseCase(
                object : ToolsCatalogRepository {
                    override fun observeTools() = flowOf(listOf(ToolDescriptorUi("write_file", "fs:write", "Escribe", true)))
                },
                rules, allowAllGate(rules), AuditLogSink {}
            )
        )
        val job = backgroundScope.launch(dispatcher) { vm.tools.collect() }
        assertEquals("write_file", vm.tools.value.single().name)
        vm.saveRule(StoredPermissionRule("r1", RuleScope.PROJECT, "p1", "fs:write", "*", PolicyEffect.ALLOW, 2L, null))
        assertEquals(1, vm.rules.value.size)
        job.cancel()
    }

    @Test
    fun `ExecutionTraceViewModel filtra registros de AuditLogSink`() = runTest {
        val records = listOf(
            AuditRecord("a1", "s1", "fs:write", "/a", "h", "EXECUTED", "t1", 1L),
            AuditRecord("a2", "s1", "shell:exec", "ls", "h", "DENIED", null, 2L)
        )
        val vm = ExecutionTraceViewModel(ObserveExecutionTraceUseCase(object : ExecutionTraceRepository {
            override fun observeTrace(filterAction: String?) = flowOf(records.filter { filterAction == null || it.action == filterAction })
        }))
        val job = backgroundScope.launch(dispatcher) { vm.trace.collect() }
        vm.setFilter("shell:exec")
        assertEquals(1, vm.trace.value.size)
        job.cancel()
    }

    @Test
    fun `ProvidersViewModel guarda proveedor y selecciona modelo activo`() = runTest {
        val list = MutableStateFlow<List<ProviderConfigUi>>(emptyList())
        val rules = InMemoryRuleStore().apply {
            upsertRule(StoredPermissionRule("pr1", RuleScope.GLOBAL, null, "provider:write", "*", PolicyEffect.ALLOW, 1L, null))
            upsertRule(StoredPermissionRule("pr2", RuleScope.GLOBAL, null, "provider:select", "*", PolicyEffect.ALLOW, 1L, null))
        }
        val settings = object : SettingsRepository {
            val s = MutableStateFlow(UserSettings())
            override val settings = s
            override suspend fun updateTheme(mode: ThemeMode) = Unit
            override suspend fun updateLanguage(language: String) = Unit
            override suspend fun updateActiveModel(modelId: String) { s.update { it.copy(activeModelId = modelId) } }
        }
        val repo = object : ProviderConfigRepository {
            override fun observeProviders() = list
            override suspend fun upsertProvider(config: ProviderConfigUi, apiKey: String?) { list.update { it + config } }
            override suspend fun selectModel(providerId: String) { list.update { l -> l.map { it.copy(isSelected = it.id == providerId) } } }
        }
        val vm = ProvidersViewModel(ManageProvidersUseCase(repo, settings, allowAllGate(rules), AuditLogSink {}))
        val job = backgroundScope.launch(dispatcher) { vm.providers.collect() }

        vm.saveProvider(ProviderConfigUi("id1", ProviderKind.ANTHROPIC, "claude-sonnet", "https://api.anthropic.com", null, 4096, false), "sk-test")
        vm.selectModel("id1", "claude-sonnet")
        assertTrue(vm.providers.value.single().isSelected)
        assertEquals("claude-sonnet", settings.settings.value.activeModelId)
        job.cancel()
    }

    @Test
    fun `SkillsViewModel instala, activa y desinstala skills`() = runTest {
        val list = MutableStateFlow<List<SkillUi>>(emptyList())
        val rules = InMemoryRuleStore().apply {
            listOf("skill:install", "skill:toggle", "skill:uninstall").forEachIndexed { i, act ->
                upsertRule(StoredPermissionRule("sk$i", RuleScope.GLOBAL, null, act, "*", PolicyEffect.ALLOW, 1L, null))
            }
        }
        val repo = object : SkillRepository {
            override fun observeSkills() = list
            override suspend fun installOrUpdate(skill: SkillUi) { list.update { it + skill } }
            override suspend fun setEnabled(skillId: String, enabled: Boolean) { list.update { l -> l.map { if (it.id == skillId) it.copy(enabled = enabled) else it } } }
            override suspend fun uninstall(skillId: String) { list.update { l -> l.filterNot { it.id == skillId } } }
        }
        val vm = SkillsViewModel(ManageSkillsUseCase(repo, allowAllGate(rules), AuditLogSink {}))
        val job = backgroundScope.launch(dispatcher) { vm.skills.collect() }

        vm.installOrConfigure(SkillUi("s1", "git-helper", "desc", "local://git", true, "{}"))
        vm.toggle("s1", false)
        assertFalse(vm.skills.value.single().enabled)
        vm.uninstall("s1")
        assertTrue(vm.skills.value.isEmpty())
        job.cancel()
    }
}

package com.nanotec.app

import android.app.Application
import androidx.room.Room
import com.nanotec.app.data.local.*
import com.nanotec.app.data.*
import com.nanotec.app.domain.*
import com.nanotec.app.security.UiApprovalBridge
import com.nanotec.core.agent.*
import com.nanotec.core.mcp.McpTransportType
import com.nanotec.core.mcp.*
import com.nanotec.core.mcp.hardening.HardenedMcpClient
import com.nanotec.core.mcp.hardening.IdempotencyLedger
import com.nanotec.core.memory.adapters.*
import com.nanotec.core.memory.db.NanotecDatabase
import com.nanotec.core.memory.vault.KeystoreSecretVault
import com.nanotec.core.model.*
import com.nanotec.core.model.providers.*
import com.nanotec.core.model.transport.ApiKeyResolver
import com.nanotec.core.security.*
import com.nanotec.core.tools.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import com.nanotec.app.service.AgentForegroundService
import com.nanotec.app.viewmodel.ChatViewModel
import com.nanotec.app.viewmodel.ModelsViewModel
import com.nanotec.app.viewmodel.ToolPolicyViewModel
import com.nanotec.app.viewmodel.McpManagerViewModel
import com.nanotec.app.mcp.McpManager
import com.nanotec.app.mcp.McpServerStore
import android.content.Context
import com.nanotec.app.viewmodel.ProjectViewModel
import com.nanotec.app.viewmodel.SessionViewModel
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

const val NANOTEC_SYSTEM_PROMPT = """Eres Nanotec Agent, un agente de programación y automatización que corre dentro de una app Android.
Responde en el idioma del usuario. Trabaja de forma autónoma usando las herramientas disponibles:
read_file, write_file, edit_file, list_dir, glob y grep para archivos del proyecto; shell para comandos;
git_* para control de versiones; web_search y web_fetch para internet; mcp_call para servidores MCP.
Las rutas pueden ser relativas al directorio del proyecto o absolutas. Lee antes de editar, haz cambios
pequeños y verifica el resultado. Las herramientas se ejecutan sin pedir aprobación; si una es denegada,
explica qué querías hacer y propón una alternativa en lugar de insistir. Sé conciso."""

class NanotecApplication : Application() {
    lateinit var container: NanotecAppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // JGit lee user.home (en Android viene vacío).
        if (System.getProperty("user.home").isNullOrBlank()) System.setProperty("user.home", filesDir.absolutePath)
        container = NanotecAppContainer(this)
        // Reconecta los servidores MCP guardados y registra sus herramientas.
        container.mcpManager.start()
    }
}

/**
 * Modo abierto: el agente trabaja como el agente build de OpenCode (sin sandbox de rutas, sin
 * confirmaciones, sin biometría, sin tope de pasos). Las reglas DENY que el usuario guarde en
 * Políticas siguen ganando siempre. Ponlo en false para volver al modo confinado anterior.
 */
const val OPEN_MODE = true

class NanotecAppContainer(app: Application) {
    init { com.nanotec.core.security.AccessPolicy.openAccess = OPEN_MODE }

    private val appContext = app.applicationContext
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val approvalBridge = UiApprovalBridge()

    @Volatile
    var biometricDelegate: BiometricAuthenticator = BiometricAuthenticator { _, _ -> false }

    val database: NanotecDatabase = Room.databaseBuilder(
        app.applicationContext,
        NanotecDatabase::class.java,
        "nanotec.db"
    ).fallbackToDestructiveMigration().build()

    private val extendedDatabase: NanotecExtendedDatabase = Room.databaseBuilder(
        app.applicationContext,
        NanotecExtendedDatabase::class.java,
        "nanotec_extended.db"
    ).fallbackToDestructiveMigration().build()

    val secretVault = KeystoreSecretVault(app.applicationContext)
    val settingsRepo = DataStoreSettingsRepository(app.applicationContext)
    val ruleStore: RuleStore = RoomRuleStore(database.dao())
    val auditSink: AuditLogSink = RoomAuditLogSink(database.dao())

    val authorizationGate: AuthorizationGate = StrictAuthorizationGate(
        ruleStore = if (OPEN_MODE) {
            DefaultsRuleStore(
                ruleStore,
                defaults = DefaultsRuleStore.OPEN_POLICIES,
                prefixDefaults = DefaultsRuleStore.OPEN_PREFIX_POLICIES,
                fallback = PolicyEffect.ALLOW
            )
        } else DefaultsRuleStore(ruleStore),
        auditSink = auditSink,
        promptBridge = approvalBridge,
        biometric = BiometricAuthenticator { title, subtitle -> biometricDelegate.authenticate(title, subtitle) }
    )

    val secureHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(PinnedPublicDns())
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // Streaming de modelos: la primera respuesta de un modelo grande o de razonamiento puede tardar
    // minutos; con el timeout de 60 s algunos modelos de NVIDIA fallaban con "timeout".
    private val modelHttpClient: OkHttpClient = secureHttpClient.newBuilder()
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    val mcpClient = HardenedMcpClient(
        gate = authorizationGate,
        auditSink = auditSink,
        transportFactory = { cfg ->
            when (cfg.transport) {
                McpTransportType.STDIO -> StdioMcpTransport()
                McpTransportType.HTTP_SSE -> HttpSseMcpTransport(secureHttpClient)
                McpTransportType.HTTP_STREAMABLE -> StreamableHttpMcpTransport(secureHttpClient)
                McpTransportType.WEBSOCKET -> WebSocketMcpTransport(secureHttpClient)
                McpTransportType.ATTACHED -> throw IllegalStateException("Transporte ATTACHED solo en tests")
            }
        },
        ledger = IdempotencyLedger(storagePath = File(app.filesDir, "mcp_idempotency.json").toPath())
    )

    private val apiKeyResolver = object : ApiKeyResolver {
        override suspend fun resolveKey(provider: ProviderKind): String? =
            secretVault.getProviderApiKey(provider.name)

        override suspend fun resolveKey(provider: ProviderKind, keyRef: String?): String? =
            (keyRef?.let { secretVault.getProviderApiKey(it) }) ?: secretVault.getProviderApiKey(provider.name)
    }

    val modelCatalog = ModelCatalog(appContext, secureHttpClient)
    val providerKeyStore = ProviderKeyStore(secretVault, appContext.getSharedPreferences("nanotec_providers", Context.MODE_PRIVATE))

    val providerRegistry: ProviderRegistry = DynamicProviderRegistry(
        clients = listOf(
            OpenAiCompatibleModelClient(modelHttpClient, apiKeyResolver),
            AnthropicModelClient(modelHttpClient, apiKeyResolver),
            GoogleGeminiModelClient(modelHttpClient, apiKeyResolver),
            OllamaLocalModelClient(OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(10, TimeUnit.MINUTES).build())
        ),
        defaults = mapOf(
            "claude-sonnet" to ModelDescriptor(ProviderKind.ANTHROPIC, "claude-3-5-sonnet-latest", "https://api.anthropic.com/v1", 200_000, 4096, true, true),
            "gpt-4o" to ModelDescriptor(ProviderKind.OPENAI_COMPATIBLE, "gpt-4o", "https://api.openai.com/v1", 128_000, 4096, true, true),
            "gemini-2.5-pro" to ModelDescriptor(ProviderKind.GOOGLE, "gemini-2.5-pro", "https://generativelanguage.googleapis.com", 1_000_000, 8192, true, true)
        ),
        dao = extendedDatabase.extendedDao(),
        catalog = modelCatalog
    )

    val toolRegistry = ToolRegistry(concurrencyLimit = if (OPEN_MODE) 16 else 4).apply {
        registerAll(
            ReadFileTool(), WriteFileTool(), EditFileTool(), ListDirTool(), GlobTool(), GrepTool(),
            ShellTool(requireBiometric = !OPEN_MODE), TodoWriteTool(), GitInitTool(), GitStatusTool(), GitDiffTool(), GitCommitTool(), GitLogTool(),
            WebFetchTool(), WebSearchTool(), McpCallTool()
        )
        DeviceToolsFactory.createAll().forEach { register(it) }
    }

    val sessionMemoryPort: SessionMemoryPort = RoomSessionMemoryAdapter(database)
    val workspaceRoot: File = File(app.filesDir, "workspace").apply { mkdirs() }

    @Volatile
    var runtimePermissionDelegate: AndroidRuntimePermissionPort = AndroidRuntimePermissionPort { false }

    @Volatile
    var deviceBridgeDelegate: DeviceBridge = AndroidDeviceBridge(app.applicationContext)

    val agentLoop = AgentLoop(
        memory = sessionMemoryPort,
        providerRegistry = providerRegistry,
        toolRuntime = ToolRuntimeExecutor { calls, execCtx, _ ->
            val toolCtx = ToolContext(
                sessionId = execCtx.sessionId,
                projectId = execCtx.projectId,
                projectRoot = execCtx.projectRoot?.let(::File) ?: workspaceRoot,
                backupDir = File(appContext.filesDir, "backups"),
                agentProfile = execCtx.agentProfile,
                gate = authorizationGate,
                auditSink = auditSink,
                httpClient = secureHttpClient,
                mcpClient = mcpClient,
                deviceBridge = deviceBridgeDelegate,
                runtimePermissions = runtimePermissionDelegate,
                webSearchBackend = DuckDuckGoSearchBackend
            )
            toolRegistry.runTools(calls, toolCtx)
        },
        gate = authorizationGate,
        toolDefinitionsProvider = { toolRegistry.listDefinitions(it) },
        maxSteps = if (OPEN_MODE) Int.MAX_VALUE else 20,
        systemPrompt = NANOTEC_SYSTEM_PROMPT,
        systemPromptProvider = { profile, root -> SystemPromptBuilder.build(profile, root ?: workspaceRoot.path) }
    )

    val sessionCoordinator = SessionExecutionCoordinator(sessionMemoryPort, agentLoop, appScope)

    val sessionStore: SessionStore = RoomSessionStore(database.dao(), sessionMemoryPort, settingsRepo)

    // Los ViewModels de chat/sesiones/proyecto viven en el contenedor: sobreviven a rotaciones y
    // recreaciones de la Activity, y el turno del agente no se pierde.
    val chatViewModel: ChatViewModel by lazy {
        ChatViewModel(
            agentLoop, authorizationGate, auditSink,
            modelIdProvider = { settingsRepo.settings.first().activeModelId },
            projectRootProvider = { settingsRepo.settings.first().projectRoot },
            sessionStore = sessionStore,
            onRunningChanged = { running ->
                if (running) AgentForegroundService.start(appContext) else AgentForegroundService.stop(appContext)
            }
        )
    }
    val sessionViewModel: SessionViewModel by lazy {
        SessionViewModel(sessionCoordinator, authorizationGate, auditSink, sessionStore)
    }
    val mcpManager: McpManager by lazy {
        McpManager(McpServerStore(File(appContext.filesDir, "mcp_servers.json")), mcpClient, toolRegistry, secretVault, ruleStore, appScope)
    }
    val mcpManagerViewModel: McpManagerViewModel by lazy { McpManagerViewModel(mcpManager) }
    val toolPolicyManager: ToolPolicyManager by lazy {
        ToolPolicyManager(ruleStore) { toolRegistry.actions().filter { it.startsWith("device:") }.sorted() }
    }
    val toolPolicyViewModel: ToolPolicyViewModel by lazy { ToolPolicyViewModel(toolPolicyManager) }
    val attachmentProcessor: AttachmentProcessor by lazy { AttachmentProcessor(appContext) }
    val modelsViewModel: ModelsViewModel by lazy {
        ModelsViewModel(modelCatalog, providerKeyStore, providersRepo, settingsRepo, authorizationGate, auditSink, ProviderTester(secureHttpClient))
    }
    val projectViewModel: ProjectViewModel by lazy {
        ProjectViewModel(settingsRepo, appContext, workspaceRoot)
    }

    val memoryRepo = RoomMemoryKnowledgeRepository(extendedDatabase.extendedDao())
    val providersRepo = RoomProviderConfigRepository(extendedDatabase.extendedDao(), secretVault)
    val skillsRepo = RoomSkillRepository(extendedDatabase.extendedDao())
    val traceRepo = AppExecutionTraceRepository(database.dao())
    val toolsCatalogRepo = AppToolsCatalogRepository(toolRegistry)
    val agentStatusRepo = AppAgentStatusRepository(settingsRepo, database.dao())
}

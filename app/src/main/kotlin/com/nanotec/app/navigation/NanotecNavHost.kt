package com.nanotec.app.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.*
import com.nanotec.app.R
import com.nanotec.app.security.UiApprovalBridge
import com.nanotec.app.theme.NanotecTheme
import com.nanotec.app.ui.*
import com.nanotec.app.viewmodel.*

private data class MainTab(val route: String, val label: String, val icon: Int)

private val mainTabs = listOf(
    MainTab("chat", "Chat", R.drawable.ic_chat_bubble),
    MainTab("providers", "Modelos", R.drawable.ic_neurology),
    MainTab("mcp", "MCP", R.drawable.ic_hub),
    MainTab("sessions", "Sesiones", R.drawable.ic_shield_person)
)

private val secondaryTitles = mapOf(
    "settings" to "Ajustes", "status" to "Estado del motor", "memory" to "Memoria", "tools_permissions" to "Reglas de permisos",
    "trace" to "Traza de ejecución", "skills" to "Skills", "project" to "Proyecto y almacenamiento",
    "custom_provider" to "Proveedor personalizado"
)

/**
 * Raíz de navegación del diseño "Material 3 Dark Technical": barra inferior de 4 destinos
 * (Chat, Modelos, MCP, Sesiones). Las pantallas secundarias se abren desde el menú de Sesiones.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NanotecAppRoot(
    chatVm: ChatViewModel,
    sessionVm: SessionViewModel,
    mcpVm: McpViewModel,
    settingsVm: SettingsViewModel,
    statusVm: AgentStatusViewModel,
    memoryVm: MemoryViewModel,
    toolsPermsVm: ToolsPermissionsViewModel,
    traceVm: ExecutionTraceViewModel,
    providersVm: ProvidersViewModel,
    skillsVm: SkillsViewModel,
    approvalBridge: UiApprovalBridge,
    projectVm: ProjectViewModel? = null,
    modelsVm: ModelsViewModel? = null,
    mcpManagerVm: McpManagerViewModel? = null,
    toolPolicyVm: ToolPolicyViewModel? = null,
    onPickFolder: () -> Unit = {},
    onGrantStorage: () -> Unit = {}
) {
    val settings by settingsVm.state.collectAsState()
    val pendingApproval by approvalBridge.pending.collectAsState()
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: "chat"
    val isMain = mainTabs.any { it.route == currentRoute }

    fun go(route: String) { navController.navigate(route) { launchSingleTop = true } }
    fun goTab(route: String) {
        navController.navigate(route) {
            popUpTo("chat") { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    NanotecTheme(themeMode = settings.themeMode) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                if (!isMain) {
                    // Pantallas secundarias: barra con botón de regreso.
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        androidx.compose.foundation.layout.Row(
                            modifier = Modifier.statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { navController.popBackStack() }) { NIcon(R.drawable.ic_arrow_back, contentDescription = "Volver") }
                            Text(secondaryTitles[currentRoute] ?: "Nanotec", style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            },
            bottomBar = {
                if (isMain) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        mainTabs.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.route,
                                onClick = { goTab(tab.route) },
                                icon = { NIcon(tab.icon, size = 24.dp) },
                                label = { Text(tab.label, style = MaterialTheme.typography.labelMedium) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            // Las pantallas principales dibujan su propia barra superior, bajo el borde del sistema.
            val content = if (isMain) PaddingValues(bottom = padding.calculateBottomPadding()) else padding
            NavHost(navController = navController, startDestination = "chat", modifier = Modifier.padding(content)) {
                composable("chat") { ChatScreen(chatVm, modelsVm) { goTab("providers") } }
                composable("providers") {
                    if (modelsVm != null) ModelsHubScreen(modelsVm) { go("custom_provider") } else ProvidersScreen(providersVm)
                }
                composable("custom_provider") { ProvidersScreen(providersVm) }
                composable("mcp") {
                    if (mcpManagerVm != null && toolPolicyVm != null) McpHubScreen(mcpManagerVm, toolPolicyVm)
                    else McpServerScreen(mcpVm)
                }
                composable("sessions") {
                    SessionsHubScreen(
                        sessionVm = sessionVm, chatVm = chatVm, projectVm = projectVm, approvalBridge = approvalBridge,
                        onOpenChat = { goTab("chat") }, onNavigate = { go(it) }, onPickFolder = onPickFolder
                    )
                }
                composable("settings") { SettingsScreen(settingsVm) }
                composable("status") { AgentStatusScreen(statusVm) }
                composable("memory") { MemoryScreen(memoryVm) }
                composable("tools_permissions") { ToolsPermissionsScreen(toolsPermsVm) }
                composable("trace") { ExecutionTraceScreen(traceVm) }
                composable("skills") { SkillsScreen(skillsVm) }
                composable("project") {
                    if (projectVm != null) ProjectScreen(projectVm, onPickFolder, onGrantStorage)
                }
            }
        }
        pendingApproval?.let { pending ->
            AuthorizationModal(pending = pending, onDecision = approvalBridge::resolve)
        }
    }
}

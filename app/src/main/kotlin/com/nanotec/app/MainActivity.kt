package com.nanotec.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import com.nanotec.app.storage.StorageAccess
import android.os.Bundle
import kotlinx.coroutines.launch
import com.nanotec.app.viewmodel.PendingAttachment
import com.nanotec.app.viewmodel.AttachmentKind
import com.nanotec.app.ui.LocalAttachmentProcessor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.IntentCompat
import android.net.Uri
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.nanotec.app.domain.*
import com.nanotec.app.navigation.NanotecAppRoot
import com.nanotec.app.security.AndroidBiometricAuthenticator
import com.nanotec.app.theme.NanotecTheme
import com.nanotec.app.viewmodel.*
import com.nanotec.core.tools.AndroidRuntimePermissionPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class MainActivity : FragmentActivity() {

    private var pendingPermResult: CompletableDeferred<Boolean>? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingPermResult?.complete(granted)
        pendingPermResult = null
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) (application as NanotecApplication).container.projectViewModel.selectFromTree(uri)
    }

    private val storagePermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { (application as NanotecApplication).container.projectViewModel.refreshAccess() }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private fun requestStorageAccess() {
        val intent = StorageAccess.settingsIntent(this)
        if (intent == null) {
            storagePermissions.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            )
        } else {
            try {
                startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                StorageAccess.fallbackSettingsIntent()?.let { runCatching { startActivity(it) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as NanotecApplication).container.projectViewModel.refreshAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = (application as NanotecApplication).container

        c.biometricDelegate = AndroidBiometricAuthenticator { this }
        c.runtimePermissionDelegate = AndroidRuntimePermissionPort { perm ->
            if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
                true
            } else {
                withContext(Dispatchers.Main) {
                    val def = CompletableDeferred<Boolean>()
                    pendingPermResult = def
                    permissionLauncher.launch(perm)
                    def.await()
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val chatVm = c.chatViewModel
        val sessionVm = c.sessionViewModel
        val projectVm = c.projectViewModel
        val mcpVm = McpViewModel(c.mcpClient, c.authorizationGate, c.auditSink)
        val settingsVm = SettingsViewModel(c.ruleStore, c.authorizationGate, c.auditSink)

        val statusVm = AgentStatusViewModel(ObserveAgentStatusUseCase(c.agentStatusRepo))
        val memoryVm = MemoryViewModel(ManageMemoryUseCase(c.memoryRepo, c.authorizationGate, c.auditSink))
        val toolsPermsVm = ToolsPermissionsViewModel(ManageToolsPermissionsUseCase(c.toolsCatalogRepo, c.ruleStore, c.authorizationGate, c.auditSink))
        val traceVm = ExecutionTraceViewModel(ObserveExecutionTraceUseCase(c.traceRepo))
        val providersVm = ProvidersViewModel(ManageProvidersUseCase(c.providersRepo, c.settingsRepo, c.authorizationGate, c.auditSink))
        val skillsVm = SkillsViewModel(ManageSkillsUseCase(c.skillsRepo, c.authorizationGate, c.auditSink))

        setContent {
            val userSettings by c.settingsRepo.settings.collectAsState(initial = UserSettings())
            NanotecTheme(themeMode = userSettings.themeMode) {
              CompositionLocalProvider(LocalAttachmentProcessor provides c.attachmentProcessor) {
                NanotecAppRoot(
                    chatVm = chatVm,
                    sessionVm = sessionVm,
                    mcpVm = mcpVm,
                    settingsVm = settingsVm,
                    statusVm = statusVm,
                    memoryVm = memoryVm,
                    toolsPermsVm = toolsPermsVm,
                    traceVm = traceVm,
                    providersVm = providersVm,
                    skillsVm = skillsVm,
                    approvalBridge = c.approvalBridge,
                    projectVm = projectVm,
                    modelsVm = c.modelsViewModel,
                    mcpManagerVm = c.mcpManagerViewModel,
                    toolPolicyVm = c.toolPolicyViewModel,
                    onPickFolder = { pickFolder.launch(null) },
                    onGrantStorage = { requestStorageAccess() }
                )
              }
            }
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    /** "Compartir con Nanotec" desde la galería, el gestor de archivos u otras apps. */
    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val c = (application as NanotecApplication).container
        val uris: List<Uri> = if (action == Intent.ACTION_SEND) {
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        intent.action = null // evita reprocesar al recrear la actividad
        c.appScope.launch {
            if (uris.isNotEmpty()) {
                val result = c.attachmentProcessor.process(uris)
                c.chatViewModel.addAttachments(result.attachments)
                if (result.errors.isNotEmpty()) c.chatViewModel.showError(result.errors.joinToString("\n"))
            } else if (!text.isNullOrBlank()) {
                c.chatViewModel.addAttachments(
                    listOf(PendingAttachment(java.util.UUID.randomUUID().toString(), "texto compartido", AttachmentKind.TEXT, text = text))
                )
            }
        }
    }

    override fun onDestroy() {
        val c = (application as NanotecApplication).container
        if (isFinishing) {
            c.biometricDelegate = com.nanotec.core.security.BiometricAuthenticator { _, _ -> false }
        }
        super.onDestroy()
    }
}

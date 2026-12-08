package com.nanotec.app.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nanotec.app.domain.SettingsRepository
import com.nanotec.app.storage.StorageAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

class ProjectViewModel(
    private val settings: SettingsRepository,
    private val appContext: Context,
    private val internalWorkspace: File
) : ViewModel() {

    /** Ruta elegida o null si se usa la carpeta interna. */
    val projectRoot: StateFlow<String?> = settings.settings
        .map { it.projectRoot }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _hasAccess = MutableStateFlow(StorageAccess.hasAccess(appContext))
    val hasAccess: StateFlow<Boolean> = _hasAccess.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val internalPath: String get() = internalWorkspace.path

    private val prefs = appContext.getSharedPreferences("nanotec_projects", Context.MODE_PRIVATE)
    private val _recents = MutableStateFlow(readRecents())

    /** Proyectos usados recientemente (el más reciente primero), para las fichas de "Proyectos y sesiones". */
    val recents: StateFlow<List<String>> = _recents.asStateFlow()

    private fun readRecents(): List<String> =
        prefs.getString("recent", "").orEmpty().split('\n').filter { it.isNotBlank() }

    private fun remember(path: String) {
        val updated = (listOf(path) + _recents.value.filterNot { it == path }).take(8)
        prefs.edit().putString("recent", updated.joinToString("\n")).apply()
        _recents.value = updated
    }

    /** Cambia al proyecto indicado (debe seguir siendo accesible). */
    fun selectProject(path: String) {
        viewModelScope.launch {
            val dir = File(path)
            if (!dir.isDirectory || !dir.canRead()) {
                _message.value = "La carpeta ya no es accesible: $path"
                return@launch
            }
            settings.updateProjectRoot(path)
            remember(path)
            _message.value = "Proyecto: $path"
        }
    }

    fun refreshAccess() { _hasAccess.value = StorageAccess.hasAccess(appContext) }

    fun selectFromTree(uri: Uri) {
        val path = StorageAccess.treeUriToPath(uri)
        if (path == null) {
            _message.value = "No se pudo interpretar la carpeta elegida."
            return
        }
        val dir = File(path)
        viewModelScope.launch {
            when {
                !StorageAccess.hasAccess(appContext) ->
                    _message.value = "Primero concede acceso a archivos y vuelve a elegir la carpeta."
                !dir.isDirectory || !dir.canRead() ->
                    _message.value = "La carpeta no es accesible desde la app: $path"
                else -> {
                    settings.updateProjectRoot(path)
                    remember(path)
                    _message.value = if (dir.canWrite()) "Proyecto: $path" else "Carpeta de solo lectura: el agente no podrá escribir."
                }
            }
        }
    }

    fun useInternal() {
        viewModelScope.launch {
            settings.updateProjectRoot(null)
            _message.value = "Usando la carpeta interna de la app."
        }
    }
}

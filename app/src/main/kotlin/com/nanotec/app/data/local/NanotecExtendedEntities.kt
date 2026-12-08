package com.nanotec.app.data.local

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.*
import com.nanotec.app.domain.*
import com.nanotec.app.theme.ThemeMode
import com.nanotec.core.memory.vault.SecretVault
import com.nanotec.core.model.ProviderKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Entity(tableName = "memory_entries")
data class MemoryEntryEntity(
    @PrimaryKey val id: String,
    val scope: String,
    val title: String,
    val content: String,
    val updatedAt: Long
)

@Entity(tableName = "provider_configs")
data class ProviderConfigEntity(
    @PrimaryKey val id: String,
    val provider: String,
    val modelId: String,
    val baseUrl: String,
    val temperature: Double?,
    val maxOutputTokens: Int,
    val isSelected: Boolean
)

@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val sourceUri: String,
    val enabled: Boolean,
    val configJson: String
)

@Dao
interface ExtendedDataDao {
    @Query("SELECT * FROM memory_entries WHERE (:q = '' OR title LIKE '%' || :q || '%' OR content LIKE '%' || :q || '%') ORDER BY updatedAt DESC")
    fun observeMemory(q: String): Flow<List<MemoryEntryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(entry: MemoryEntryEntity)

    @Query("DELETE FROM memory_entries WHERE id = :id")
    suspend fun deleteMemory(id: String)

    @Query("SELECT * FROM provider_configs ORDER BY isSelected DESC, modelId ASC")
    fun observeProviders(): Flow<List<ProviderConfigEntity>>

    @Query("SELECT * FROM provider_configs ORDER BY isSelected DESC, modelId ASC")
    suspend fun listProvidersOnce(): List<ProviderConfigEntity>

    @Query("DELETE FROM provider_configs WHERE id = :id")
    suspend fun deleteProvider(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProvider(cfg: ProviderConfigEntity)

    @Query("UPDATE provider_configs SET isSelected = (id = :selectedId)")
    suspend fun selectProvider(selectedId: String)

    @Query("SELECT * FROM skills ORDER BY name ASC")
    fun observeSkills(): Flow<List<SkillEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSkill(skill: SkillEntity)

    @Query("UPDATE skills SET enabled = :enabled WHERE id = :id")
    suspend fun setSkillEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM skills WHERE id = :id")
    suspend fun deleteSkill(id: String)
}

private val Context.nanotecDataStore by preferencesDataStore(name = "nanotec_settings")

class DataStoreSettingsRepository(private val context: Context) : SettingsRepository {
    private val keyTheme = stringPreferencesKey("theme_mode")
    private val keyLang = stringPreferencesKey("language")
    private val keyModel = stringPreferencesKey("active_model_id")
    private val keyProject = stringPreferencesKey("project_root")
    private val keyLastSession = stringPreferencesKey("last_session_id")

    override val settings: Flow<UserSettings> = context.nanotecDataStore.data.map { prefs ->
        UserSettings(
            themeMode = runCatching { ThemeMode.valueOf(prefs[keyTheme] ?: "DARK") }.getOrDefault(ThemeMode.DARK),
            language = prefs[keyLang] ?: "es",
            activeModelId = prefs[keyModel] ?: "claude-sonnet",
            projectRoot = prefs[keyProject]?.takeIf { it.isNotBlank() },
            lastSessionId = prefs[keyLastSession] ?: "default"
        )
    }

    override suspend fun updateTheme(mode: ThemeMode) {
        context.nanotecDataStore.edit { it[keyTheme] = mode.name }
    }

    override suspend fun updateLanguage(language: String) {
        context.nanotecDataStore.edit { it[keyLang] = language }
    }

    override suspend fun updateActiveModel(modelId: String) {
        context.nanotecDataStore.edit { it[keyModel] = modelId }
    }

    override suspend fun updateProjectRoot(path: String?) {
        context.nanotecDataStore.edit { if (path.isNullOrBlank()) it.remove(keyProject) else it[keyProject] = path }
    }

    override suspend fun updateLastSession(sessionId: String) {
        context.nanotecDataStore.edit { it[keyLastSession] = sessionId }
    }
}

class RoomMemoryKnowledgeRepository(private val dao: ExtendedDataDao) : MemoryKnowledgeRepository {
    override fun observeEntries(query: String): Flow<List<MemoryEntryUi>> =
        dao.observeMemory(query).map { list -> list.map { MemoryEntryUi(it.id, it.scope, it.title, it.content, it.updatedAt) } }

    override suspend fun upsertEntry(entry: MemoryEntryUi) =
        dao.upsertMemory(MemoryEntryEntity(entry.id, entry.scope, entry.title, entry.content, entry.updatedAt))

    override suspend fun deleteEntry(id: String) = dao.deleteMemory(id)
}

class RoomProviderConfigRepository(
    private val dao: ExtendedDataDao,
    private val vault: SecretVault
) : ProviderConfigRepository {
    override fun observeProviders(): Flow<List<ProviderConfigUi>> =
        dao.observeProviders().map { list ->
            list.map { ProviderConfigUi(it.id, ProviderKind.valueOf(it.provider), it.modelId, it.baseUrl, it.temperature, it.maxOutputTokens, it.isSelected) }
        }

    override suspend fun upsertProvider(config: ProviderConfigUi, apiKey: String?) {
        dao.upsertProvider(ProviderConfigEntity(config.id, config.provider.name, config.modelId, config.baseUrl, config.temperature, config.maxOutputTokens, config.isSelected))
        if (!apiKey.isNullOrBlank()) {
            val clean = apiKey.trim()
            // Clave por configuración (permite NVIDIA + OpenAI a la vez) y respaldo por tipo de proveedor.
            vault.putProviderApiKey(config.id, clean)
            vault.putProviderApiKey(config.provider.name, clean)
        }
    }

    override suspend fun selectModel(providerId: String) = dao.selectProvider(providerId)

    override suspend fun deleteProvider(providerId: String) {
        dao.deleteProvider(providerId)
        runCatching { vault.deleteProviderApiKey(providerId) }
    }
}

class RoomSkillRepository(private val dao: ExtendedDataDao) : SkillRepository {
    override fun observeSkills(): Flow<List<SkillUi>> =
        dao.observeSkills().map { list -> list.map { SkillUi(it.id, it.name, it.description, it.sourceUri, it.enabled, it.configJson) } }

    override suspend fun installOrUpdate(skill: SkillUi) =
        dao.upsertSkill(SkillEntity(skill.id, skill.name, skill.description, skill.sourceUri, skill.enabled, skill.configJson))

    override suspend fun setEnabled(skillId: String, enabled: Boolean) = dao.setSkillEnabled(skillId, enabled)
    override suspend fun uninstall(skillId: String) = dao.deleteSkill(skillId)
}

package com.nanotec.core.memory.vault

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

interface SecretVault {
    suspend fun putProviderApiKey(providerKey: String, apiKey: String)
    suspend fun getProviderApiKey(providerKey: String): String?
    suspend fun deleteProviderApiKey(providerKey: String)
    suspend fun putMcpHeaders(refId: String, headers: Map<String, String>)
    suspend fun getMcpHeaders(refId: String): Map<String, String>
    suspend fun deleteMcpHeaders(refId: String)
}

class KeystoreSecretVault(context: Context) : SecretVault {
    private val appContext = context.applicationContext
    private val headerMapSerializer = MapSerializer(String.serializer(), String.serializer())
    private val json = Json

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            "nanotec_secret_vault",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    override suspend fun putProviderApiKey(providerKey: String, apiKey: String) =
        withContext(Dispatchers.IO) { commit("provider:$providerKey", apiKey) }

    override suspend fun getProviderApiKey(providerKey: String): String? =
        withContext(Dispatchers.IO) { prefs.getString("provider:$providerKey", null) }

    override suspend fun deleteProviderApiKey(providerKey: String) =
        withContext(Dispatchers.IO) { remove("provider:$providerKey") }

    override suspend fun putMcpHeaders(refId: String, headers: Map<String, String>) =
        withContext(Dispatchers.IO) {
            val encoded = json.encodeToString(headerMapSerializer, headers)
            commit("mcp_headers:$refId", encoded)
        }

    override suspend fun getMcpHeaders(refId: String): Map<String, String> =
        withContext(Dispatchers.IO) {
            val raw = prefs.getString("mcp_headers:$refId", null)
                ?: return@withContext emptyMap()
            runCatching { json.decodeFromString(headerMapSerializer, raw) }
                .getOrDefault(emptyMap())
        }

    override suspend fun deleteMcpHeaders(refId: String) =
        withContext(Dispatchers.IO) { remove("mcp_headers:$refId") }

    private fun commit(key: String, value: String) {
        check(prefs.edit().putString(key, value).commit()) { "No se pudo guardar el secreto" }
    }

    private fun remove(key: String) {
        check(prefs.edit().remove(key).commit()) { "No se pudo eliminar el secreto" }
    }
}

package com.nanotec.core.mcp.hardening

import com.nanotec.core.security.NioCompat
import com.nanotec.core.security.StrictAuthorizationGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID

sealed interface IdempotencyState {
    data object PendingPreSend : IdempotencyState
    data object TransmittedAmbiguous : IdempotencyState
    data class Succeeded(val resultJson: String) : IdempotencyState
}

/** Ledger LRU con TTL y persistencia atómica opcional. Null en storagePath activa memoria para pruebas. */
class IdempotencyLedger(
    private val storagePath: Path? = defaultStoragePath(),
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry(val state: IdempotencyState, val updatedAt: Long)

    private val mutex = Mutex()
    private val loadMutex = Mutex()
    private val entries = LinkedHashMap<String, Entry>()

    @Volatile
    private var loaded = false

    init {
        require(ttlMs > 0) { "ttlMs debe ser positivo" }
        require(maxEntries > 0) { "maxEntries debe ser positivo" }
    }

    suspend fun acquireOrGet(key: String): IdempotencyState? = mutex.withLock {
        ensureLoaded()
        val existing = getValidEntryLocked(key)
        if (existing != null) {
            persistLocked()
            return@withLock existing
        }
        entries[key] = Entry(IdempotencyState.PendingPreSend, clockMs())
        trimToLimitLocked()
        try {
            persistLocked()
        } catch (e: Exception) {
            // Sin registro durable no hay garantía de idempotencia tras un reinicio: no se
            // continúa y no se deja una entrada "fantasma" en memoria.
            entries.remove(key)
            throw java.io.IOException("No se pudo guardar el registro de idempotencia MCP", e)
        }
        null
    }

    suspend fun isPreSend(key: String): Boolean = mutex.withLock {
        ensureLoaded()
        getValidEntryLocked(key) is IdempotencyState.PendingPreSend
    }

    suspend fun markTransmitted(key: String) = mutex.withLock {
        ensureLoaded()
        entries[key] = Entry(IdempotencyState.TransmittedAmbiguous, clockMs())
        trimToLimitLocked()
        persistLocked()
    }

    suspend fun markSucceeded(key: String, resultJson: String) = mutex.withLock {
        ensureLoaded()
        entries[key] = Entry(IdempotencyState.Succeeded(resultJson), clockMs())
        trimToLimitLocked()
        persistLocked()
    }

    suspend fun releaseIfPreSend(key: String) = mutex.withLock {
        ensureLoaded()
        if (entries[key]?.state is IdempotencyState.PendingPreSend) {
            entries.remove(key)
            persistLocked()
        }
    }

    suspend fun entryCountForTest(): Int = mutex.withLock {
        ensureLoaded()
        purgeExpiredLocked()
        entries.size
    }

    private fun getValidEntryLocked(key: String): IdempotencyState? {
        val entry = entries[key] ?: return null
        if (isExpired(entry)) {
            entries.remove(key)
            return null
        }
        // LRU y TTL deslizante: un acceso válido mueve la entrada al final.
        entries.remove(key)
        entries[key] = entry.copy(updatedAt = clockMs())
        return entry.state
    }

    private fun isExpired(entry: Entry): Boolean =
        clockMs() - entry.updatedAt >= ttlMs

    private fun purgeExpiredLocked() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (isExpired(iterator.next().value)) iterator.remove()
        }
    }

    private fun trimToLimitLocked() {
        purgeExpiredLocked()
        while (entries.size > maxEntries) {
            val eldest = entries.entries.firstOrNull()?.key ?: break
            entries.remove(eldest)
        }
    }

    /** Aviso de la última carga: p. ej. el archivo estaba dañado y se apartó. Null si todo fue bien. */
    @Volatile
    var loadWarning: String? = null
        private set

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadMutex.withLock {
            if (loaded) return@withLock
            val path = storagePath
            if (path != null && Files.exists(path)) {
                withContext(Dispatchers.IO) { loadFrom(path) }
            }
            trimToLimitLocked()
            loaded = true
        }
    }

    private fun loadFrom(path: Path) {
        val text = try {
            NioCompat.readUtf8(path)
        } catch (e: java.io.IOException) {
            // Error de lectura (no de formato): no se descarta el archivo; se propaga para que no
            // se sobrescriba un registro posiblemente válido con uno vacío.
            throw java.io.IOException("No se pudo leer el registro de idempotencia MCP", e)
        }
        try {
            val root = Json.parseToJsonElement(text).jsonObject
            root["entries"]?.jsonArray.orEmpty().forEach { element ->
                val obj = element.jsonObject
                val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val updatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull ?: return@forEach
                val state = when (obj["state"]?.jsonPrimitive?.contentOrNull) {
                    "PENDING_PRE_SEND" -> IdempotencyState.PendingPreSend
                    "TRANSMITTED_AMBIGUOUS" -> IdempotencyState.TransmittedAmbiguous
                    "SUCCEEDED" -> IdempotencyState.Succeeded(obj["resultJson"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    else -> null
                }
                if (state != null) entries[key] = Entry(state, updatedAt)
            }
        } catch (e: Exception) {
            // Formato dañado: se aparta el archivo (con marca de tiempo, para poder recuperarlo) y se
            // arranca vacío; el aviso queda disponible para mostrarlo al usuario.
            entries.clear()
            val quarantine = path.resolveSibling(path.fileName.toString() + ".corrupt-" + clockMs())
            val moved = runCatching { Files.move(path, quarantine, StandardCopyOption.REPLACE_EXISTING) }.isSuccess
            loadWarning = "El registro de idempotencia MCP estaba dañado" +
                if (moved) " y se guardó una copia como ${quarantine.fileName}; se inició uno nuevo." else "; se inició uno nuevo."
        }
    }

    private suspend fun persistLocked() {
        val path = storagePath ?: return
        withContext(Dispatchers.IO) {
            Files.createDirectories(path.toAbsolutePath().parent)
            val document = buildJsonObject {
                put("version", 1)
                putJsonArray("entries") {
                    entries.forEach { (key, entry) ->
                        add(buildJsonObject {
                            put("key", key)
                            put("updatedAt", entry.updatedAt)
                            when (val state = entry.state) {
                                IdempotencyState.PendingPreSend -> put("state", "PENDING_PRE_SEND")
                                IdempotencyState.TransmittedAmbiguous -> put("state", "TRANSMITTED_AMBIGUOUS")
                                is IdempotencyState.Succeeded -> {
                                    put("state", "SUCCEEDED")
                                    put("resultJson", state.resultJson)
                                }
                            }
                        })
                    }
                }
            }.toString()
            val temporary = path.resolveSibling(path.fileName.toString() + ".tmp." + UUID.randomUUID())
            try {
                NioCompat.writeUtf8(temporary, document, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                try {
                    Files.move(
                        temporary,
                        path,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
                }
                restrictToOwner(path)
            } finally {
                runCatching { Files.deleteIfExists(temporary) }
            }
        }
    }

    /** Permisos 0600. Si el sistema de archivos no soporta POSIX se usa la API File (Android). */
    private fun restrictToOwner(path: Path) {
        try {
            Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        } catch (_: UnsupportedOperationException) {
            val file = path.toFile()
            file.setReadable(false, false); file.setWritable(false, false)
            file.setReadable(true, true); file.setWritable(true, true)
        } catch (_: java.io.IOException) {
            // El archivo ya está en el directorio privado de la app; no es motivo para fallar.
        }
    }

    companion object {
        private const val DEFAULT_TTL_MS = 24 * 60 * 60 * 1000L
        private const val DEFAULT_MAX_ENTRIES = 10_000

        /** Path.of no existe en Android 10; user.home puede ser null (se fija en Application). */
        fun defaultStoragePath(): Path = NioCompat.pathOf(
            System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: System.getProperty("java.io.tmpdir") ?: ".",
            ".nanotec",
            "idempotency-ledger.json"
        )

        fun computeKey(
            requestId: String,
            server: String,
            tool: String,
            args: JsonObject,
            sessionId: String,
            projectId: String?
        ): String {
            val argsHash = StrictAuthorizationGate.sha256(args.toString())
            val namespace = sessionId + ":" + (projectId ?: "-")
            return StrictAuthorizationGate.sha256("$namespace:$requestId:$server:$tool:$argsHash")
        }
    }
}

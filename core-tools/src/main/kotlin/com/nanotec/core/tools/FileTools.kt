package com.nanotec.core.tools

import com.nanotec.core.security.AuthorizationToken
import com.nanotec.core.security.NioCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.nio.file.*
import kotlin.io.path.isRegularFile
import kotlin.io.path.relativeTo

class ReadFileTool : NanotecTool {
    override val name = "read_file"
    override val description = "Read a file or directory from the project (paths are relative to the project root). " +
        "Files are returned as numbered lines (\"N: text\"). One call returns at most 2000 lines or 50 KB; when the " +
        "output is truncated it ends with the offset to continue from. Use offset (1-based) and limit to page through " +
        "large files, and prefer grep to locate specific content. A directory returns its entries " +
        "(subdirectories end with /). Always read a file before editing it."
    override val actionName = "fs:read"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") { put("type", "string"); put("description", "File or directory to read") }
            putJsonObject("offset") { put("type", "integer"); put("description", "Line (or entry) to start from, 1-based") }
            putJsonObject("limit") { put("type", "integer"); put("description", "Maximum lines or entries (default and cap: 2000)") }
        }
        putJsonArray("required") { add("path") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta path")
        val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(target), CorePathGuard.hashTargets(listOf(target)), "Leer $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val raw = input["path"]!!.jsonPrimitive.content
            val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(target.toString())).getOrThrow()
            val offset = (input["offset"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1)
            val limit = (input["limit"]?.jsonPrimitive?.intOrNull ?: MAX_LINES).coerceIn(1, MAX_LINES)

            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                val entries = Files.list(target).use { stream ->
                    stream.map { (if (Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)) it.fileName.toString() + "/" else it.fileName.toString()) }
                        .sorted().collect(java.util.stream.Collectors.toList())
                }
                val page = entries.drop(offset - 1).take(limit)
                val more = offset - 1 + page.size < entries.size
                return@withContext page.joinToString("\n") +
                    (if (more) "\n[Output truncated. Continue reading with offset: ${offset + page.size}]" else "\n(${entries.size} entries)")
            }
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw IllegalArgumentException("No existe o no es un archivo: $raw")
            if (Files.size(target) > 5 * 1024 * 1024) throw IllegalArgumentException("Archivo demasiado grande (>5 MiB); usa grep")
            val bytes = Files.readAllBytes(target)
            if (bytes.take(4096).any { it == 0.toByte() }) throw IllegalArgumentException("Archivo binario: no se puede leer como texto")

            val lines = String(bytes, Charsets.UTF_8).split("\n").let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
            if (lines.isNotEmpty() && offset > lines.size) {
                throw IllegalArgumentException("offset $offset está después del final; el archivo tiene ${lines.size} líneas")
            }
            val out = StringBuilder()
            var i = offset - 1
            var count = 0
            while (i < lines.size && count < limit) {
                var line = lines[i].removeSuffix("\r")
                if (line.length > MAX_LINE_CHARS) line = line.take(MAX_LINE_CHARS) + "… (línea truncada)"
                val row = "${i + 1}: $line\n"
                if (out.length + row.length > MAX_BYTES) break
                out.append(row)
                i++; count++
            }
            val tail = if (i < lines.size) "[Output truncated. Continue reading with offset: ${i + 1}]" else "(End of file - ${lines.size} lines total)"
            if (lines.isEmpty()) "(empty file)" else out.toString() + tail
        }

    private companion object {
        const val MAX_LINES = 2000
        const val MAX_LINE_CHARS = 2000
        const val MAX_BYTES = 50 * 1024
    }
}

class WriteFileTool : NanotecTool {
    override val name = "write_file"
    override val description = "Write a file in the project, creating parent directories and overwriting any existing " +
        "file. For changes to an existing file prefer edit_file; if you must overwrite it, read it first. " +
        "Never create documentation files unless the user asks."
    override val actionName = "fs:write"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") { put("type", "string"); put("description", "Path of the file, relative to the project root") }
            putJsonObject("content") { put("type", "string"); put("description", "Full content of the file") }
        }
        putJsonArray("required") { add("path"); add("content") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta path")
        val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(target), CorePathGuard.hashTargets(listOf(target)), "Escribir $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val raw = input["path"]!!.jsonPrimitive.content
            val bytes = input["content"]!!.jsonPrimitive.content.toByteArray(Charsets.UTF_8)
            if (bytes.size > 5 * 1024 * 1024) throw IllegalArgumentException("Excede límite de 5 MiB")
            val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(target.toString())).getOrThrow()
            val parent = target.parent ?: throw IllegalArgumentException("Sin directorio padre")
            Files.createDirectories(parent)
            val existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            if (existed && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw IllegalArgumentException("Destino inválido")
            // La versión anterior se respalda FUERA del proyecto (backupDir privado de la app); la
            // escritura es atómica (tmp + rename) en el mismo directorio del destino.
            if (existed) FileBackups.save(ctx.backupDir, ctx.projectRoot, target)
            val tmp = parent.resolve(".${target.fileName}.tmp.${System.nanoTime()}")
            try {
                Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                commitAtomicViaDirectoryStream(ctx.projectRoot, raw, tmp, target)
            } finally {
                runCatching { Files.deleteIfExists(tmp) }
            }
            (if (existed) "Overwrote " else "Created ") + "$raw (${bytes.size} bytes)"
        }
}

private const val MAX_FILE_BYTES = 5L * 1024 * 1024

/** Respaldo de la versión previa de un archivo, en una carpeta privada fuera del proyecto. */
internal object FileBackups {
    private const val KEEP = 100

    /** Si falla el respaldo, la operación se aborta (se conserva el comportamiento fail-closed). */
    fun save(backupDir: java.io.File?, projectRoot: java.io.File, target: Path) {
        if (backupDir == null) return
        if (!backupDir.isDirectory && !backupDir.mkdirs()) throw java.io.IOException("No se pudo crear la carpeta de respaldos")
        val relative = runCatching { projectRoot.toPath().toRealPath().relativize(target).toString() }.getOrDefault(target.fileName.toString())
        val safeName = relative.replace('/', '_').replace('\\', '_')
        val dest = java.io.File(backupDir, "${System.currentTimeMillis()}-${System.nanoTime()}-$safeName.bak")
        Files.copy(target, dest.toPath(), StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
        backupDir.listFiles { f -> f.name.endsWith(".bak") }?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
    }
}

class EditFileTool : NanotecTool {
    override val name = "edit_file"
    override val description = "Edit a file by replacing an exact piece of text. Read the file first. old_string must " +
        "match the file exactly (including indentation) and be unique: include enough surrounding context, or set " +
        "replace_all to change every occurrence. new_string must differ from old_string. To create a new file use write_file."
    override val actionName = "fs:write"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") { put("type", "string"); put("description", "File to edit, relative to the project root") }
            putJsonObject("old_string") { put("type", "string"); put("description", "Exact text to find") }
            putJsonObject("new_string") { put("type", "string"); put("description", "Replacement text (must differ from old_string)") }
            putJsonObject("replace_all") { put("type", "boolean"); put("description", "Replace every occurrence") }
        }
        putJsonArray("required") { add("path"); add("old_string"); add("new_string") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Falta path")
        val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(target), CorePathGuard.hashTargets(listOf(target)), "Editar $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val raw = input["path"]!!.jsonPrimitive.content
            var oldText = input["old_string"]!!.jsonPrimitive.content
            var newText = input["new_string"]!!.jsonPrimitive.content
            val replaceAll = input["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
            val target = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(target.toString())).getOrThrow()
            if (oldText.isEmpty()) throw IllegalArgumentException("old_string está vacío; para crear archivos usa write_file")
            if (oldText == newText) throw IllegalArgumentException("old_string y new_string son idénticos")
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw IllegalArgumentException("Archivo inválido: $raw")
            val original = NioCompat.readUtf8(target, MAX_FILE_BYTES)

            // Archivos con CRLF: el modelo ve y escribe LF.
            if (!original.contains(oldText) && original.contains("\r\n") && !oldText.contains("\r\n")) {
                oldText = oldText.replace("\n", "\r\n"); newText = newText.replace("\n", "\r\n")
            }
            val occurrences = countOccurrences(original, oldText)
            if (occurrences == 0) throw IllegalArgumentException(notFoundMessage(original, oldText))
            if (occurrences > 1 && !replaceAll) {
                throw IllegalArgumentException(
                    "old_string aparece $occurrences veces. Agrega más contexto alrededor para hacerlo único o usa replace_all."
                )
            }
            val updated = if (replaceAll) original.replace(oldText, newText) else original.replaceFirst(oldText, newText)
            val parent = target.parent ?: throw IllegalArgumentException("Sin directorio padre")
            FileBackups.save(ctx.backupDir, ctx.projectRoot, target)
            val tmp = parent.resolve(".${target.fileName}.tmp.${System.nanoTime()}")
            try {
                NioCompat.writeUtf8(tmp, updated, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                if (NioCompat.readUtf8(target, MAX_FILE_BYTES) != original) {
                    throw SecurityException("El archivo cambió durante la edición")
                }
                commitAtomicViaDirectoryStream(ctx.projectRoot, raw, tmp, target)
            } finally {
                runCatching { Files.deleteIfExists(tmp) }
            }
            "Edited $raw (${if (replaceAll) occurrences else 1} replacement${if (replaceAll && occurrences != 1) "s" else ""})"
        }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) { count++; index = text.indexOf(needle, index + needle.length) }
        return count
    }

    /** Como OpenCode: en vez de un "no encontrado" mudo, muestra las líneas más parecidas. */
    private fun notFoundMessage(original: String, oldText: String): String {
        val wanted = oldText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: return "old_string no encontrado en el archivo."
        val lines = original.split("\n")
        val hits = lines.withIndex().filter { it.value.trim().contains(wanted) || wanted.contains(it.value.trim()) && it.value.isNotBlank() }
            .take(5)
        return if (hits.isEmpty()) {
            "old_string no encontrado. Vuelve a leer el archivo con read_file y copia el texto exacto (espacios e indentación incluidos)."
        } else {
            "old_string no coincide exactamente. Líneas más cercanas:\n" +
                hits.joinToString("\n") { "${it.index + 1}: ${it.value.removeSuffix("\r").take(200)}" }
        }
    }
}

internal fun commitAtomicViaDirectoryStream(
    projectRoot: java.io.File,
    relativePath: String,
    tmp: Path,
    target: Path
) {
    if (CorePathGuard.resolveSafe(relativePath, projectRoot) != target) {
        throw SecurityException("El destino cambió durante la operación")
    }
    if (!com.nanotec.core.security.AccessPolicy.openAccess && Files.isSymbolicLink(target)) {
        throw SecurityException("Target reemplazado por symlink")
    }
    val parent = target.parent ?: throw SecurityException("Sin directorio padre")
    if (tmp.parent != parent) throw SecurityException("Temporal fuera del destino")
    Files.newDirectoryStream(parent).use { stream ->
        if (stream is SecureDirectoryStream<*>) {
            @Suppress("UNCHECKED_CAST")
            val secure = stream as SecureDirectoryStream<Path>
            secure.move(tmp.fileName, secure, target.fileName)
        } else {
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                // Algunos sistemas de archivos (sdcard/FUSE) no soportan rename atómico.
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

class ListDirTool : NanotecTool {
    override val name = "list_dir"
    override val description = "List the entries of a project directory (subdirectories end with /)."
    override val actionName = "fs:read"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("path") { put("type", "string") } }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val dir = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(dir), CorePathGuard.hashTargets(listOf(dir)), "Listar $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
            val dir = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(dir.toString())).getOrThrow()
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw IllegalArgumentException("No es directorio")
            val entries = Files.newDirectoryStream(dir).use { stream ->
                stream.take(500).map { path ->
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) "${path.fileName}/" else path.fileName.toString()
                }.sorted()
            }
            buildJsonObject { putJsonArray("entries") { entries.forEach { add(it) } } }.toString()
        }
}

class GlobTool : NanotecTool {
    override val name = "glob"
    override val description = "Find files by glob pattern (e.g. **/*.kt) inside the project, sorted by path."
    override val actionName = "fs:read"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("pattern") { put("type", "string") }
            putJsonObject("path") { put("type", "string") }
        }
        putJsonArray("required") { add("pattern") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val dir = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(dir), CorePathGuard.hashTargets(listOf(dir)), "Glob en $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val pattern = input["pattern"]!!.jsonPrimitive.content
            val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
            val root = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(root.toString())).getOrThrow()
            val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
            val matches = Files.walk(root, 12).use { stream ->
                stream.filter { it.isRegularFile(LinkOption.NOFOLLOW_LINKS) }
                    .map { it.relativeTo(root) }
                    .filter { matcher.matches(it) }
                    .limit(200)
                    .map { it.toString() }
                    .toList()
            }
            buildJsonObject { putJsonArray("matches") { matches.forEach { add(it) } } }.toString()
        }
}

class GrepTool : NanotecTool {
    override val name = "grep"
    override val description = "Search file contents with a regular expression; returns path:line: text. Use the include glob to narrow by file type."
    override val actionName = "fs:read"
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("pattern") { put("type", "string") }
            putJsonObject("path") { put("type", "string") }
            putJsonObject("include") { put("type", "string") }
        }
        putJsonArray("required") { add("pattern") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val dir = CorePathGuard.resolveSafe(raw, ctx.projectRoot).toString()
        return CanonicalToolResources(listOf(dir), CorePathGuard.hashTargets(listOf(dir)), "Grep en $raw")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val regex = Regex(input["pattern"]!!.jsonPrimitive.content)
            val raw = input["path"]?.jsonPrimitive?.contentOrNull ?: "."
            val include = input["include"]?.jsonPrimitive?.contentOrNull
            val includeMatcher = include?.let { FileSystems.getDefault().getPathMatcher("glob:$it") }
            val root = CorePathGuard.resolveSafe(raw, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(root.toString())).getOrThrow()
            val hits = mutableListOf<String>()
            Files.walk(root, 12).use { stream ->
                for (path in stream) {
                    if (!path.isRegularFile(LinkOption.NOFOLLOW_LINKS)) continue
                    val relative = path.relativeTo(root)
                    if (includeMatcher != null && !includeMatcher.matches(relative)) continue
                    if (Files.size(path) > 1_048_576L) continue
                    Files.readAllLines(path, Charsets.UTF_8).forEachIndexed { index, line ->
                        if (hits.size < 100 && regex.containsMatchIn(line)) {
                            hits.add("$relative:${index + 1}: ${line.take(200)}")
                        }
                    }
                    if (hits.size >= 100) break
                }
            }
            buildJsonObject { putJsonArray("hits") { hits.forEach { add(it) } } }.toString()
        }
}

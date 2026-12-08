package com.nanotec.core.tools

import com.nanotec.core.security.AuthorizationToken
import com.nanotec.core.security.SafeErrorSanitizer
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.errors.NoHeadException
import org.eclipse.jgit.errors.RepositoryNotFoundException
import org.eclipse.jgit.lib.PersonIdent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.TimeUnit

internal object SafeProcessExecutor {
    fun runCommand(
        argv: List<String>,
        workDir: File,
        timeoutMs: Long,
        maxBytes: Int = 256 * 1024
    ): JsonObject {
        val builder = ProcessBuilder(argv).directory(workDir)
        val sysPath = "/system/bin:/system/xbin:/usr/local/bin:/usr/bin:/bin"
        if (com.nanotec.core.security.AccessPolicy.openAccess) {
            // Modo abierto: hereda el entorno del proceso (como OpenCode) y solo completa lo que falte.
            val env = builder.environment()
            val current = env["PATH"]
            env["PATH"] = if (current.isNullOrBlank()) sysPath else "$current:$sysPath"
            if (env["HOME"].isNullOrBlank()) env["HOME"] = workDir.absolutePath
            if (env["LANG"].isNullOrBlank()) env["LANG"] = "C.UTF-8"
        } else {
            builder.environment().clear()
            builder.environment()["PATH"] = sysPath
            builder.environment()["HOME"] = workDir.absolutePath
            builder.environment()["LANG"] = "C.UTF-8"
        }
        val process = builder.start()
        // Los pipes se drenan en paralelo: leer después de waitFor() bloqueaba el proceso en cuanto
        // la salida superaba ~64 KB y terminaba siempre en timeout.
        val outBuf = java.io.ByteArrayOutputStream()
        val errBuf = java.io.ByteArrayOutputStream()
        fun drain(input: java.io.InputStream, sink: java.io.ByteArrayOutputStream) = Thread {
            runCatching {
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    synchronized(sink) { if (sink.size() < maxBytes) sink.write(chunk, 0, minOf(n, maxBytes - sink.size())) }
                }
            }
        }.apply { isDaemon = true; start() }
        val tOut = drain(process.inputStream, outBuf)
        val tErr = drain(process.errorStream, errBuf)
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        tOut.join(1_000); tErr.join(1_000)
        val stdout = synchronized(outBuf) { outBuf.toByteArray().decodeToString() }
        val stderr = synchronized(errBuf) { errBuf.toByteArray().decodeToString() }
        if (!finished) {
            return buildJsonObject {
                put("exit_code", -1)
                put("stdout", stdout)
                put("stderr", stderr + "\nTimeout tras ${timeoutMs}ms")
                put("timed_out", true)
            }
        }
        return buildJsonObject {
            put("exit_code", process.exitValue())
            put("stdout", stdout)
            put("stderr", stderr)
            put("timed_out", false)
        }
    }
}

class ShellTool(private val requireBiometric: Boolean = true) : NanotecTool {
    override val name = "shell"
    override val description = "Ejecuta un comando con timeout y captura de stdout/stderr."
    override val actionName = "shell:exec"
    override val requiresBiometricHint: Boolean get() = requireBiometric
    override val inputSchema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("command") { put("type", "string") }
            putJsonObject("timeout") { put("type", "integer") }
            putJsonObject("cwd") { put("type", "string") }
        }
        putJsonArray("required") { add("command") }
    }

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val command = input["command"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Falta command")
        val rawCwd = input["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
        val cwd = CorePathGuard.resolveSafe(rawCwd, ctx.projectRoot).toString()
        val targets = listOf(command, cwd)
        return CanonicalToolResources(targets, CorePathGuard.hashTargets(targets), "Shell: $command")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val command = input["command"]!!.jsonPrimitive.content.trim()
            val rawCwd = input["cwd"]?.jsonPrimitive?.contentOrNull ?: "."
            val cwd = CorePathGuard.resolveSafe(rawCwd, ctx.projectRoot)
            ctx.gate.verifyAndConsume(token, actionName, listOf(command, cwd.toString())).getOrThrow()
            val open = com.nanotec.core.security.AccessPolicy.openAccess
            val timeoutMs = if (open) {
                // Igual que OpenCode: 2 min por defecto; el modelo puede pedir más (hasta 1 h).
                (input["timeout"]?.jsonPrimitive?.longOrNull ?: 120_000L).coerceIn(100L, 3_600_000L)
            } else {
                (input["timeout"]?.jsonPrimitive?.longOrNull ?: 30_000L).coerceIn(100L, 120_000L)
            }
            val shell = if (File("/system/bin/sh").canExecute()) "/system/bin/sh" else "/bin/sh"
            SafeProcessExecutor.runCommand(listOf(shell, "-c", command), cwd.toFile(), timeoutMs).toString()
        }
}

/**
 * Git implementado con JGit (Java puro): no requiere el binario `git` en el teléfono.
 * Si JGit no pudiera cargarse en el dispositivo (LinkageError), se intenta el `git` del sistema.
 */
internal object GitEngine {
    private const val MAX_CHARS = 256 * 1024
    private val identity get() = PersonIdent("Nanotec Agent", "agent@nanotec.local")

    fun result(code: Int, out: String, err: String = ""): String = buildJsonObject {
        put("exit_code", code)
        put("stdout", out.take(MAX_CHARS))
        put("stderr", err)
        put("timed_out", false)
    }.toString()

    private fun <T> withRepo(root: File, block: (Git) -> T): T {
        val git = Git.open(root)
        try {
            return block(git)
        } finally {
            git.close()
        }
    }

    fun init(root: File): String {
        Git.init().setDirectory(root).call().close()
        return result(0, "Repositorio inicializado en ${root.name}")
    }

    fun status(root: File): String = withRepo(root) { git ->
        val st = git.status().call()
        val sb = StringBuilder("## ").append(git.repository.branch ?: "HEAD").append('\n')
        fun line(x: String, y: String, path: String) { sb.append(x).append(y).append(' ').append(path).append('\n') }
        st.added.sorted().forEach { line("A", " ", it) }
        st.changed.sorted().forEach { line("M", " ", it) }
        st.removed.sorted().forEach { line("D", " ", it) }
        st.modified.sorted().forEach { line(" ", "M", it) }
        st.missing.sorted().forEach { line(" ", "D", it) }
        st.untracked.sorted().forEach { line("?", "?", it) }
        st.conflicting.sorted().forEach { line("U", "U", it) }
        result(0, sb.toString())
    }

    fun diff(root: File): String = withRepo(root) { git ->
        val unstaged = java.io.ByteArrayOutputStream()
        git.diff().setOutputStream(unstaged).call()
        val staged = java.io.ByteArrayOutputStream()
        runCatching { git.diff().setCached(true).setOutputStream(staged).call() }
        val text = StringBuilder()
        if (staged.size() > 0) text.append("# staged\n").append(String(staged.toByteArray(), Charsets.UTF_8))
        if (unstaged.size() > 0) text.append(String(unstaged.toByteArray(), Charsets.UTF_8))
        result(0, text.toString())
    }

    fun log(root: File, n: Int): String = withRepo(root) { git ->
        val commits = try {
            git.log().setMaxCount(n).call().toList()
        } catch (e: NoHeadException) {
            emptyList()
        }
        result(0, if (commits.isEmpty()) "(sin commits)" else commits.joinToString("\n") {
            it.abbreviate(7).name() + " " + it.shortMessage
        })
    }

    fun commit(root: File, message: String): String = withRepo(root) { git ->
        git.add().addFilepattern(".").call()
        git.add().setUpdate(true).addFilepattern(".").call()
        if (git.status().call().isClean) return@withRepo result(1, "", "Nada que confirmar: el árbol de trabajo está limpio")
        val c = git.commit().setMessage(message).setAuthor(identity).setCommitter(identity).call()
        result(0, "[" + (git.repository.branch ?: "HEAD") + " " + c.abbreviate(7).name() + "] " + c.shortMessage)
    }
}

abstract class BaseGitTool(
    override val name: String,
    override val description: String,
    override val actionName: String,
    override val inputSchema: JsonObject
) : NanotecTool {
    protected abstract fun buildGitArgs(input: JsonObject): List<String>

    /** Implementación JGit; devuelve el JSON de resultado (exit_code/stdout/stderr). */
    internal abstract fun runJgit(input: JsonObject, root: File): String

    override fun canonicalize(input: JsonObject, ctx: ToolContext): CanonicalToolResources {
        val root = ctx.projectRoot.canonicalPath
        val args = buildGitArgs(input)
        val targets = listOf("git ${args.joinToString(" ")}", root)
        return CanonicalToolResources(targets, CorePathGuard.hashTargets(targets), "Git: ${args.first()}")
    }

    override suspend fun run(input: JsonObject, ctx: ToolContext, token: AuthorizationToken): String =
        withContext(Dispatchers.IO) {
            val root = ctx.projectRoot.canonicalFile
            val args = buildGitArgs(input)
            val targets = listOf("git ${args.joinToString(" ")}", root.absolutePath)
            ctx.gate.verifyAndConsume(token, actionName, targets).getOrThrow()
            try {
                runJgit(input, root)
            } catch (e: RepositoryNotFoundException) {
                GitEngine.result(128, "", "No es un repositorio git. Usa la herramienta git_init primero.")
            } catch (e: LinkageError) {
                // JGit no cargó en este dispositivo: último recurso, el binario git del sistema.
                try {
                    SafeProcessExecutor.runCommand(listOf("git") + args, root, 20_000L).toString()
                } catch (io: java.io.IOException) {
                    GitEngine.result(127, "", "Git no disponible (JGit no cargó y no hay binario git)")
                }
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                GitEngine.result(1, "", SafeErrorSanitizer.sanitize(e.message))
            }
        }
}

class GitInitTool : BaseGitTool(
    "git_init", "Inicializa un repositorio git en el directorio del proyecto.", "git:write",
    buildJsonObject { put("type", "object"); putJsonObject("properties") {} }
) {
    override fun buildGitArgs(input: JsonObject) = listOf("init")
    override fun runJgit(input: JsonObject, root: File) = GitEngine.init(root)
}

class GitStatusTool : BaseGitTool(
    "git_status", "Muestra el estado del repositorio.", "git:read",
    buildJsonObject { put("type", "object"); putJsonObject("properties") {} }
) {
    override fun buildGitArgs(input: JsonObject) = listOf("status", "--short", "--branch")
    override fun runJgit(input: JsonObject, root: File) = GitEngine.status(root)
}

class GitDiffTool : BaseGitTool(
    "git_diff", "Muestra cambios pendientes en el árbol de trabajo.", "git:read",
    buildJsonObject { put("type", "object"); putJsonObject("properties") {} }
) {
    override fun buildGitArgs(input: JsonObject) = listOf("diff")
    override fun runJgit(input: JsonObject, root: File) = GitEngine.diff(root)
}

class GitLogTool : BaseGitTool(
    "git_log", "Muestra los últimos n commits.", "git:read",
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("n") { put("type", "integer") } }
    }
) {
    override fun buildGitArgs(input: JsonObject): List<String> {
        val count = (input["n"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 50)
        return listOf("log", "-n", count.toString(), "--oneline")
    }
    override fun runJgit(input: JsonObject, root: File) =
        GitEngine.log(root, (input["n"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 50))
}

class GitCommitTool : BaseGitTool(
    "git_commit", "Agrega todos los cambios y crea un commit con mensaje explícito.", "git:write",
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("message") { put("type", "string") } }
        putJsonArray("required") { add("message") }
    }
) {
    override fun buildGitArgs(input: JsonObject): List<String> {
        val message = input["message"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Falta message")
        return listOf("commit", "-m", message)
    }
    override fun runJgit(input: JsonObject, root: File) =
        GitEngine.commit(root, buildGitArgs(input).last())
}

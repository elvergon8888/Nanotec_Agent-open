package com.nanotec.core.security

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal object PathGuard {
    fun resolveSafePath(rawPath: String, rootDir: File): Path {
        if (rawPath.isBlank()) throw SecurityException("Ruta vacía")
        if (AccessPolicy.openAccess) {
            val p = Paths.get(rawPath)
            val base = rootDir.toPath().toAbsolutePath().normalize()
            return (if (p.isAbsolute) p else base.resolve(p)).normalize()
        }
        val relative = Paths.get(rawPath)
        if (relative.isAbsolute) throw SecurityException("Se requiere una ruta relativa")
        val rootReal = rootDir.toPath().toRealPath()
        if (!Files.isDirectory(rootReal)) throw SecurityException("projectRoot inválido")
        val candidate = rootReal.resolve(relative).normalize()
        if (candidate == rootReal || !candidate.startsWith(rootReal)) {
            throw SecurityException("Path traversal fuera de projectRoot")
        }
        var current = rootReal
        for (part in rootReal.relativize(candidate)) {
            current = current.resolve(part)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw SecurityException("Symlink no permitido en ruta de escritura")
            }
        }
        return candidate
    }
}

internal object AtomicFileCommit {
    fun commitWithParentCheck(
        rootDir: File,
        relativePath: String,
        tmpFile: Path,
        target: Path
    ) {
        val parent = target.parent ?: throw SecurityException("Sin directorio padre")
        if (tmpFile.parent != parent) throw SecurityException("Temporal fuera del directorio destino")
        val checkedTarget = PathGuard.resolveSafePath(relativePath, rootDir)
        if (checkedTarget != target) throw SecurityException("El destino cambió durante la operación")
        if (!AccessPolicy.openAccess && Files.isSymbolicLink(target)) {
            throw SecurityException("Target reemplazado por symlink")
        }

        Files.newDirectoryStream(parent).use { stream ->
            if (stream is SecureDirectoryStream<*>) {
                @Suppress("UNCHECKED_CAST")
                val secure = stream as SecureDirectoryStream<Path>
                secure.move(tmpFile.fileName, secure, target.fileName)
            } else {
                // Fallback portable: conserva atomicidad del rename, pero no elimina toda la
                // carrera de intercambio de directorios sin soporte de SecureDirectoryStream.
                Files.move(
                    tmpFile,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            }
        }
    }
}

class WriteService(private val gate: AuthorizationGate) {
    suspend fun write(
        rootDir: File,
        relativePath: String,
        content: String,
        token: AuthorizationToken,
        maxBytes: Int = 5 * 1024 * 1024
    ): Result<String> {
        var temporary: Path? = null
        return try {
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (bytes.size > maxBytes) {
                return Result.failure(IllegalArgumentException("Excede límite de tamaño"))
            }
            val target = PathGuard.resolveSafePath(relativePath, rootDir)
            gate.verifyAndConsume(token, ACTION, listOf(target.toString()))
                .getOrElse { return Result.failure(SecurityException(SafeErrorSanitizer.sanitize(it.message))) }

            val parent = target.parent ?: return Result.failure(IllegalArgumentException("Sin directorio padre"))
            Files.createDirectories(parent)
            if (PathGuard.resolveSafePath(relativePath, rootDir) != target) {
                return Result.failure(SecurityException("El destino cambió durante la operación"))
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    return Result.failure(SecurityException("Destino no regular"))
                }
                val backup = parent.resolve(".${target.fileName}.nanotec.bak")
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
            }

            val tempPath = parent.resolve(".${target.fileName}.tmp.${System.nanoTime()}")
            temporary = tempPath
            Files.write(tempPath, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            AtomicFileCommit.commitWithParentCheck(rootDir, relativePath, tempPath, target)
            Result.success("Escrito ${bytes.size} bytes")
        } catch (e: SecurityException) {
            Result.failure(SecurityException(SafeErrorSanitizer.sanitize(e.message), e))
        } catch (e: Exception) {
            Result.failure(
                SafeErrorSanitizer.knownFileFailure(e)?.let { IllegalStateException(it, e) }
                    ?: SafeErrorSanitizer.unexpectedFileFailure(e)
            )
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private companion object {
        const val ACTION = "fs:write"
    }
}

class EditService(private val gate: AuthorizationGate) {
    suspend fun edit(
        rootDir: File,
        relativePath: String,
        oldText: String,
        newText: String,
        token: AuthorizationToken
    ): Result<String> {
        var temporary: Path? = null
        return try {
            val target = PathGuard.resolveSafePath(relativePath, rootDir)
            // fs:write autoriza la lectura local estrictamente necesaria para calcular el diff.
            gate.verifyAndConsume(token, ACTION, listOf(target.toString()))
                .getOrElse { return Result.failure(SecurityException(SafeErrorSanitizer.sanitize(it.message))) }

            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                return Result.failure(IllegalArgumentException("Archivo objetivo inválido"))
            }
            val original = NioCompat.readUtf8(target, MAX_EDIT_BYTES)
            if (!original.contains(oldText)) {
                return Result.failure(IllegalArgumentException("Bloque oldText no encontrado"))
            }
            val updated = original.replaceFirst(oldText, newText)
            val parent = target.parent ?: return Result.failure(IllegalArgumentException("Sin directorio padre"))
            val backup = parent.resolve(".${target.fileName}.nanotec.bak")
            Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)

            val tempPath = parent.resolve(".${target.fileName}.tmp.${System.nanoTime()}")
            temporary = tempPath
            NioCompat.writeUtf8(tempPath, updated, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) ||
                NioCompat.readUtf8(target, MAX_EDIT_BYTES) != original
            ) {
                return Result.failure(SecurityException("El archivo cambió durante la edición"))
            }
            AtomicFileCommit.commitWithParentCheck(rootDir, relativePath, tempPath, target)
            Result.success("Edición aplicada")
        } catch (e: SecurityException) {
            Result.failure(SecurityException(SafeErrorSanitizer.sanitize(e.message), e))
        } catch (e: Exception) {
            Result.failure(
                SafeErrorSanitizer.knownFileFailure(e)?.let { IllegalStateException(it, e) }
                    ?: SafeErrorSanitizer.unexpectedFileFailure(e)
            )
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private companion object {
        const val ACTION = "fs:write"
        const val MAX_EDIT_BYTES = 5L * 1024 * 1024
    }
}

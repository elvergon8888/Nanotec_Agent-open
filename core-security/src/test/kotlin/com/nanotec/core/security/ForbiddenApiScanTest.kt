package com.nanotec.core.security

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * NA-004: impide reintroducir APIs Java 9+/11+ que no existen en Android 10 (API 29). Compilar con
 * Java 17 no las detecta; fallarían en el dispositivo con NoSuchMethodError. Escanea el código de
 * producción de TODOS los módulos.
 */
class ForbiddenApiScanTest {
    private val forbidden = listOf(
        "Files.readString" to Regex("""\bFiles\.readString\b"""),
        "Files.writeString" to Regex("""\bFiles\.writeString\b"""),
        "Path.of" to Regex("""\bPath\.of\("""),
        "Files.mismatch" to Regex("""\bFiles\.mismatch\b"""),
        "InputStream.readAllBytes()" to Regex("""\.readAllBytes\(\)"""),
        "InputStream.readNBytes" to Regex("""\.readNBytes\("""),
        "InputStream.transferTo" to Regex("""\.transferTo\("""),
        "List.of/Set.of/Map.of" to Regex("""\b(List|Set|Map)\.of\("""),
        "Map.entry" to Regex("""\bMap\.entry\("""),
        "Stream.toList()" to Regex("""\.stream\(\)[^\n]*\.toList\(\)"""),
        "String.strip/isBlank Java" to Regex("""\.(strip|stripLeading|stripTrailing)\(\)"""),
        "Optional.isEmpty" to Regex("""Optional[^\n]*\.isEmpty\(\)"""),
        "HexFormat" to Regex("""\bHexFormat\b""")
    )

    private fun projectRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return dir ?: error("No se encontró settings.gradle.kts")
    }

    @Test
    fun `el codigo de produccion no usa APIs ausentes en Android 10`() {
        val root = projectRoot()
        val violations = mutableListOf<String>()
        root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".git" && it.name != ".gradle" }
            .filter { it.isFile && it.extension == "kt" && it.invariantSeparatorsPath.contains("/src/main/") }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    val code = line.trim()
                    if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return@forEachIndexed
                    forbidden.forEach { (name, regex) ->
                        if (regex.containsMatchIn(line)) {
                            violations += "${file.relativeTo(root).invariantSeparatorsPath}:${index + 1}: $name"
                        }
                    }
                }
            }
        assertTrue("APIs incompatibles con Android 10:\n" + violations.joinToString("\n"), violations.isEmpty())
    }
}

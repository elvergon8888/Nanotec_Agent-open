package com.nanotec.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import com.nanotec.app.viewmodel.AttachmentKind
import com.nanotec.app.viewmodel.PendingAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

data class AttachmentResult(val attachments: List<PendingAttachment>, val errors: List<String>)

/**
 * Prepara lo que el usuario adjunta en el chat:
 *  - imágenes: se copian a la carpeta privada de la app, se corrigen por EXIF y se reducen (≤1600 px, JPEG);
 *  - PDF: se renderizan las primeras páginas como imágenes (requiere modelo con visión);
 *  - texto, código, JSON, CSV, Markdown, DOCX…: se extrae su texto y se envía dentro del mensaje.
 */
class AttachmentProcessor(private val context: Context) {
    private val dir = File(context.filesDir, "attachments").apply { mkdirs() }

    suspend fun process(uris: List<Uri>): AttachmentResult = withContext(Dispatchers.IO) {
        val ok = mutableListOf<PendingAttachment>()
        val errors = mutableListOf<String>()
        for (uri in uris) {
            val name = displayName(uri)
            try {
                ok += processOne(uri, name)
            } catch (e: Exception) {
                errors += "$name: ${e.message ?: "no se pudo leer"}"
            }
        }
        AttachmentResult(ok, errors)
    }

    private fun processOne(uri: Uri, name: String): List<PendingAttachment> {
        val mime = (context.contentResolver.getType(uri) ?: guessMime(name)).lowercase()
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("image/") -> listOf(imageAttachment(uri, name))
            mime == "application/pdf" || ext == "pdf" -> pdfPages(uri, name)
            ext == "docx" -> listOf(textAttachment(name, docxText(uri)))
            isTextLike(mime, ext) -> listOf(textAttachment(name, readText(uri)))
            else -> throw IllegalArgumentException("formato no soportado ($mime)")
        }
    }

    private fun imageAttachment(uri: Uri, name: String): PendingAttachment {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("no se pudo abrir")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE * 2) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalArgumentException("imagen inválida")
        val rotated = rotateByExif(decoded, bytes)
        val scale = MAX_SIDE.toFloat() / maxOf(rotated.width, rotated.height)
        val finalBitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(rotated, (rotated.width * scale).toInt(), (rotated.height * scale).toInt(), true)
        } else rotated
        return savedImage(finalBitmap, name)
    }

    private fun savedImage(bitmap: Bitmap, name: String): PendingAttachment {
        val file = File(dir, UUID.randomUUID().toString() + ".jpg")
        // Fondo blanco: JPEG no tiene transparencia (capturas PNG con alfa).
        val flat = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        file.outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        return PendingAttachment(UUID.randomUUID().toString(), name, AttachmentKind.IMAGE, file.absolutePath, "image/jpeg")
    }

    private fun rotateByExif(bitmap: Bitmap, bytes: ByteArray): Bitmap {
        val orientation = runCatching {
            ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
    }

    private fun pdfPages(uri: Uri, name: String): List<PendingAttachment> {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IllegalArgumentException("no se pudo abrir")
        return pfd.use { fd ->
            PdfRenderer(fd).use { renderer ->
                val total = renderer.pageCount
                (0 until minOf(total, MAX_PDF_PAGES)).map { index ->
                    renderer.openPage(index).use { page ->
                        val width = 1200
                        val height = (width.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        savedImage(bmp, "$name (pág. ${index + 1}/$total)")
                    }
                }
            }
        }
    }

    private fun docxText(uri: Uri): String {
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        val xml = zip.readBytes().decodeToString()
                        return xml.replace("</w:p>", "\n").replace("<w:tab/>", "\t").replace("<w:br/>", "\n")
                            .replace(Regex("<[^>]+>"), "")
                            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                            .replace("&quot;", "\"").replace("&apos;", "'")
                            .trim().take(MAX_TEXT_CHARS)
                    }
                    entry = zip.nextEntry
                }
            }
        }
        throw IllegalArgumentException("DOCX sin texto legible")
    }

    private fun readText(uri: Uri): String {
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes().take(MAX_TEXT_CHARS * 2).toByteArray() }
            ?: throw IllegalArgumentException("no se pudo abrir")
        if (raw.take(4096).any { it == 0.toByte() }) throw IllegalArgumentException("archivo binario")
        val text = raw.decodeToString()
        return if (text.length > MAX_TEXT_CHARS) text.take(MAX_TEXT_CHARS) + "\n…(archivo truncado)" else text
    }

    private fun textAttachment(name: String, text: String): PendingAttachment =
        PendingAttachment(UUID.randomUUID().toString(), name, AttachmentKind.TEXT, text = text)

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "archivo"
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "pdf" -> "application/pdf"; "json" -> "application/json"; "md", "txt", "log" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun isTextLike(mime: String, ext: String): Boolean =
        mime.startsWith("text/") || mime == "application/json" || mime == "application/xml" ||
            mime == "application/javascript" || mime == "application/x-sh" || mime == "application/yaml" ||
            ext in TEXT_EXTENSIONS

    private companion object {
        const val MAX_SIDE = 1600
        const val MAX_PDF_PAGES = 5
        const val MAX_TEXT_CHARS = 120_000
        val TEXT_EXTENSIONS = setOf(
            "txt", "md", "json", "csv", "tsv", "xml", "html", "htm", "css", "js", "ts", "tsx", "jsx", "kt", "kts",
            "java", "py", "rb", "go", "rs", "c", "h", "cpp", "hpp", "cs", "sh", "yml", "yaml", "toml", "ini", "cfg",
            "gradle", "properties", "sql", "log", "tex", "swift", "php", "lua", "r", "gitignore", "env"
        )
    }
}

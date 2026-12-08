package com.nanotec.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Bloques de Markdown soportados (suficiente para respuestas de un LLM sin dependencias extra). */
internal sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Code(val lang: String, val code: String) : MdBlock
    data class Item(val marker: String, val indent: Int, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Table(val rows: List<String>) : MdBlock
    data class Para(val text: String) : MdBlock
    data object Rule : MdBlock
}

internal fun parseMarkdown(source: String): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val out = mutableListOf<MdBlock>()
    val para = StringBuilder()
    fun flushPara() {
        if (para.isNotBlank()) out.add(MdBlock.Para(para.toString().trim()))
        para.clear()
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            trimmed.startsWith("```") -> {
                flushPara()
                val lang = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i]); i++
                }
                // Un bloque sin cerrar (respuesta en streaming) se muestra igualmente.
                out.add(MdBlock.Code(lang, code.toString()))
            }
            trimmed.isEmpty() -> flushPara()
            Regex("^#{1,6}\\s+.*").matches(trimmed) -> {
                flushPara()
                val level = trimmed.takeWhile { it == '#' }.length
                out.add(MdBlock.Heading(level, trimmed.drop(level).trim()))
            }
            Regex("^([-*_])(\\s*\\1){2,}$").matches(trimmed) -> { flushPara(); out.add(MdBlock.Rule) }
            trimmed.startsWith(">") -> {
                flushPara()
                out.add(MdBlock.Quote(trimmed.removePrefix(">").trim()))
            }
            trimmed.startsWith("|") -> {
                flushPara()
                val rows = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith("|")) { rows.add(lines[i].trim()); i++ }
                i--
                out.add(MdBlock.Table(rows))
            }
            Regex("^\\s*([-*+]|\\d+[.)])\\s+.*").matches(line) -> {
                flushPara()
                val indent = line.takeWhile { it == ' ' }.length / 2
                val marker = Regex("^\\s*([-*+]|\\d+[.)])\\s+").find(line)!!.groupValues[1]
                val text = line.replaceFirst(Regex("^\\s*([-*+]|\\d+[.)])\\s+"), "")
                out.add(MdBlock.Item(if (marker[0].isDigit()) marker else "•", indent, text))
            }
            else -> { if (para.isNotEmpty()) para.append(' '); para.append(trimmed) }
        }
        i++
    }
    flushPara()
    return out
}

private val linkRegex = Regex("^\\[([^\\]]+)]\\(([^)\\s]+)\\)")

internal fun AnnotatedString.Builder.appendInline(text: String, codeBg: Color, linkColor: Color) {
    var i = 0
    val plain = StringBuilder()
    fun flush() { if (plain.isNotEmpty()) { append(plain.toString()); plain.clear() } }
    while (i < text.length) {
        val c = text[i]
        when {
            c == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i) {
                    flush()
                    pushStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg))
                    append(text.substring(i + 1, end)); pop()
                    i = end + 1; continue
                }
            }
            text.startsWith("**", i) || text.startsWith("__", i) -> {
                val mark = text.substring(i, i + 2)
                val end = text.indexOf(mark, i + 2)
                if (end > i + 2) {
                    flush()
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    appendInline(text.substring(i + 2, end), codeBg, linkColor); pop()
                    i = end + 2; continue
                }
            }
            c == '*' && i + 1 < text.length && !text[i + 1].isWhitespace() -> {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1 && !text[end - 1].isWhitespace()) {
                    flush()
                    pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    appendInline(text.substring(i + 1, end), codeBg, linkColor); pop()
                    i = end + 1; continue
                }
            }
            c == '~' && text.startsWith("~~", i) -> {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    flush()
                    pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                    appendInline(text.substring(i + 2, end), codeBg, linkColor); pop()
                    i = end + 2; continue
                }
            }
            c == '[' -> {
                val m = linkRegex.find(text.substring(i))
                if (m != null) {
                    flush()
                    pushStyle(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
                    append(m.groupValues[1]); pop()
                    pushStyle(SpanStyle(color = linkColor.copy(alpha = 0.7f), fontSize = 12.sp))
                    append(" (" + m.groupValues[2] + ")"); pop()
                    i += m.value.length; continue
                }
            }
        }
        plain.append(c); i++
    }
    flush()
}

@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val linkColor = MaterialTheme.colorScheme.primary
    SelectionContainer {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MdBlock.Heading -> Text(
                        buildAnnotatedString { appendInline(block.text, codeBg, linkColor) },
                        style = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        },
                        fontWeight = FontWeight.Bold
                    )
                    is MdBlock.Para -> Text(buildAnnotatedString { appendInline(block.text, codeBg, linkColor) })
                    is MdBlock.Item -> Row(modifier = Modifier.padding(start = (12 * block.indent).dp)) {
                        Text(block.marker + " ", fontWeight = FontWeight.Bold)
                        Text(buildAnnotatedString { appendInline(block.text, codeBg, linkColor) })
                    }
                    is MdBlock.Quote -> Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(linkColor))
                        Text(
                            buildAnnotatedString { appendInline(block.text, codeBg, linkColor) },
                            modifier = Modifier.padding(start = 8.dp),
                            fontStyle = FontStyle.Italic
                        )
                    }
                    is MdBlock.Table -> MarkdownTable(block.rows, codeBg, linkColor)
                    is MdBlock.Rule -> HorizontalDivider()
                    is MdBlock.Code -> CodeBlock(block.lang, block.code)
                }
            }
        }
    }
}

@Composable
private fun MarkdownTable(rows: List<String>, codeBg: androidx.compose.ui.graphics.Color, linkColor: androidx.compose.ui.graphics.Color) {
    fun cells(row: String) = row.trim().trim('|').split('|').map { it.trim() }
    val isSeparator = { row: String -> row.all { it == '|' || it == '-' || it == ':' || it == ' ' } }
    val data = rows.filterNot(isSeparator).map(::cells)
    if (data.isEmpty()) return
    val columns = data.maxOf { it.size }
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .horizontalScroll(rememberScrollState())
    ) {
        data.forEachIndexed { rowIndex, row ->
            Row(modifier = Modifier.background(if (rowIndex == 0) MaterialTheme.colorScheme.surfaceContainer else androidx.compose.ui.graphics.Color.Transparent)) {
                for (c in 0 until columns) {
                    Text(
                        buildAnnotatedString { appendInline(row.getOrElse(c) { "" }, codeBg, linkColor) },
                        modifier = Modifier.widthIn(min = 88.dp, max = 220.dp).padding(horizontal = 8.dp, vertical = 6.dp),
                        style = if (rowIndex == 0) MaterialTheme.typography.labelMedium else com.nanotec.app.theme.NanotecText.monoSm,
                        fontWeight = if (rowIndex == 0) FontWeight.SemiBold else null
                    )
                }
            }
            if (rowIndex < data.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun CodeBlock(lang: String, code: String) {
    val clipboard = LocalClipboardManager.current
    val copied = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(copied.value) {
        if (copied.value) { kotlinx.coroutines.delay(1500); copied.value = false }
    }
    Column(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 12.dp, end = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Text(
                lang.trim().replace(Regex("\\s+"), " · ").ifBlank { "código" },
                style = com.nanotec.app.theme.NanotecText.monoSm,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = { clipboard.setText(AnnotatedString(code)); copied.value = true }) {
                NIcon(com.nanotec.app.R.drawable.ic_content_copy, size = 16.dp)
                Spacer(Modifier.width(4.dp))
                Text(if (copied.value) "Copiado" else "Copiar", style = MaterialTheme.typography.labelMedium)
            }
        }
        Text(
            code,
            style = com.nanotec.app.theme.NanotecText.monoMd,
            softWrap = false,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp)
        )
    }
}

package ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 轻量 Markdown：自有实现，不引第三方渲染库（许可证与体积都省）。
 * 支持标题/段落/引用/列表/代码围栏/表格/分隔线，行内粗斜体、行内代码、链接。
 * 解析是纯函数可单测；渲染对长文本走 remember 缓存，流式更新只重解析当前消息。
 */
sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class ListBlock(val ordered: Boolean, val items: List<String>) : MdBlock
    data class Code(val language: String, val code: String) : MdBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
}

private val HEADING = Regex("^(#{1,6})\\s+(.*)$")
private val UL_ITEM = Regex("^\\s*[-*+]\\s+(.*)$")
private val OL_ITEM = Regex("^\\s*\\d+[.)]\\s+(.*)$")
private val TABLE_SEP = Regex("^\\|?[\\s:|-]+\\|?$")

private fun splitTableRow(line: String): List<String> =
    line.trim().trim('|').split('|').map { it.trim() }

fun parseMarkdown(source: String): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").split("\n")
    val blocks = mutableListOf<MdBlock>()
    var i = 0
    val paragraph = StringBuilder()
    fun flushParagraph() {
        val text = paragraph.toString().trim()
        if (text.isNotEmpty()) blocks += MdBlock.Paragraph(text)
        paragraph.clear()
    }
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        when {
            trimmed.startsWith("```") -> {
                flushParagraph()
                val language = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    code.appendLine(lines[i]); i++
                }
                blocks += MdBlock.Code(language, code.toString().trimEnd('\n'))
            }
            HEADING.matches(trimmed) -> {
                flushParagraph()
                val m = HEADING.matchEntire(trimmed)!!
                blocks += MdBlock.Heading(m.groupValues[1].length, m.groupValues[2].trim())
            }
            trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                flushParagraph(); blocks += MdBlock.Rule
            }
            trimmed.startsWith(">") -> {
                flushParagraph()
                val quote = StringBuilder()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quote.appendLine(lines[i].trim().removePrefix(">").trim()); i++
                }
                blocks += MdBlock.Quote(quote.toString().trim())
                continue
            }
            UL_ITEM.matches(line) || OL_ITEM.matches(line) -> {
                flushParagraph()
                val ordered = OL_ITEM.matches(line)
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val m = (if (ordered) OL_ITEM else UL_ITEM).matchEntire(lines[i]) ?: break
                    items += m.groupValues[1].trim(); i++
                }
                blocks += MdBlock.ListBlock(ordered, items)
                continue
            }
            trimmed.contains('|') && i + 1 < lines.size &&
                TABLE_SEP.matches(lines[i + 1].trim()) && lines[i + 1].contains('-') -> {
                flushParagraph()
                val header = splitTableRow(trimmed)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                    rows += splitTableRow(lines[i]); i++
                }
                blocks += MdBlock.Table(header, rows)
                continue
            }
            trimmed.isEmpty() -> flushParagraph()
            else -> {
                if (paragraph.isNotEmpty()) paragraph.append('\n')
                paragraph.append(trimmed)
            }
        }
        i++
    }
    flushParagraph()
    return blocks
}

/** 行内解析：**粗**、*斜*、`代码`、[文字](链接)。链接以 annotation 标出供点击。 */
fun inlineAnnotated(text: String, linkColor: Color, codeBg: Color): AnnotatedString =
    buildAnnotatedString {
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 2) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(inlineAnnotated(text.substring(i + 2, end), linkColor, codeBg))
                        }
                        i = end + 2
                    } else { append(text[i]); i++ }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i) {
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
                            append(text.substring(i + 1, end))
                        }
                        i = end + 1
                    } else { append(text[i]); i++ }
                }
                text[i] == '[' -> {
                    val close = text.indexOf("](", i)
                    val end = if (close > i) text.indexOf(')', close + 2) else -1
                    if (close > i && end > close) {
                        val url = text.substring(close + 2, end).trim()
                        pushStringAnnotation("URL", url)
                        withStyle(
                            SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                        ) { append(text.substring(i + 1, close)) }
                        pop()
                        i = end + 1
                    } else { append(text[i]); i++ }
                }
                text[i] == '*' || text[i] == '_' -> {
                    val end = text.indexOf(text[i], i + 1)
                    if (end > i + 1) {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(text.substring(i + 1, end))
                        }
                        i = end + 1
                    } else { append(text[i]); i++ }
                }
                else -> { append(text[i]); i++ }
            }
        }
    }

private val CODE_KEYWORDS = setOf(
    "fun", "val", "var", "class", "object", "interface", "if", "else", "when", "for",
    "while", "return", "import", "package", "public", "private", "static", "void",
    "int", "def", "function", "const", "let", "new", "null", "true", "false",
    "suspend", "data", "sealed", "enum", "try", "catch", "throw", "in", "is", "as",
)

/** 极简代码着色：关键字/字符串/注释/数字。够读，不追求语法完备。 */
fun highlightCode(code: String, keyword: Color, string: Color, comment: Color, number: Color): AnnotatedString =
    buildAnnotatedString {
        var i = 0
        while (i < code.length) {
            val rest = code.substring(i)
            when {
                rest.startsWith("//") || rest.startsWith("#") && (i == 0 || code[i - 1] == '\n') -> {
                    val end = code.indexOf('\n', i).let { if (it < 0) code.length else it }
                    withStyle(SpanStyle(color = comment)) { append(code.substring(i, end)) }
                    i = end
                }
                code[i] == '"' || code[i] == '\'' -> {
                    var end = i + 1
                    while (end < code.length && code[end] != code[i] && code[end] != '\n') {
                        if (code[end] == '\\') end++
                        end++
                    }
                    end = minOf(end + 1, code.length)
                    withStyle(SpanStyle(color = string)) { append(code.substring(i, end)) }
                    i = end
                }
                code[i].isDigit() -> {
                    var end = i
                    while (end < code.length && (code[end].isDigit() || code[end] == '.')) end++
                    withStyle(SpanStyle(color = number)) { append(code.substring(i, end)) }
                    i = end
                }
                code[i].isLetter() || code[i] == '_' -> {
                    var end = i
                    while (end < code.length && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                    val word = code.substring(i, end)
                    if (word in CODE_KEYWORDS) {
                        withStyle(SpanStyle(color = keyword, fontWeight = FontWeight.Bold)) { append(word) }
                    } else append(word)
                    i = end
                }
                else -> { append(code[i]); i++ }
            }
        }
    }

@Composable
fun MarkdownText(text: String, onOpenLink: (String) -> Unit, modifier: Modifier = Modifier) {
    // 超长文本（流式中途的巨型输出）降级纯文本，避免每帧全量解析卡顿；上限外仍可选中复制。
    if (text.length > 60_000) {
        SelectionContainer { Text(text, modifier = modifier, style = MaterialTheme.typography.bodyMedium) }
        return
    }
    val blocks = remember(text) { parseMarkdown(text) }
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> Text(
                    inlineAnnotated(block.text, linkColor, codeBg),
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineSmall
                        2 -> MaterialTheme.typography.titleLarge
                        3 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.Bold,
                )
                is MdBlock.Paragraph -> InlineText(block.text, onOpenLink)
                is MdBlock.Quote -> Row {
                    Box(
                        Modifier.background(MaterialTheme.colorScheme.primary)
                            .padding(horizontal = 2.dp, vertical = 10.dp),
                    )
                    InlineText(
                        block.text, onOpenLink,
                        modifier = Modifier.padding(start = 8.dp),
                        italic = true,
                    )
                }
                is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    block.items.forEachIndexed { index, item ->
                        Row {
                            Text(
                                if (block.ordered) uiTextFormat("{0}. ", index + 1) else uiText("• "),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            InlineText(item, onOpenLink, modifier = Modifier.weight(1f))
                        }
                    }
                }
                is MdBlock.Code -> CodeBlock(block)
                is MdBlock.Table -> TableBlock(block, onOpenLink)
                MdBlock.Rule -> Box(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.outlineVariant)
                        .padding(vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun InlineText(
    text: String,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    italic: Boolean = false,
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val themed = remember(text, linkColor, codeBg) { inlineAnnotated(text, linkColor, codeBg) }
    SelectionContainer {
        ClickableText(
            text = themed,
            modifier = modifier,
            style = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
            ),
            onClick = { offset ->
                themed.getStringAnnotations("URL", offset, offset)
                    .firstOrNull()?.let { onOpenLink(it.item) }
            },
        )
    }
}

@Composable
private fun CodeBlock(block: MdBlock.Code) {
    val clipboard = LocalClipboardManager.current
    val keyword = MaterialTheme.colorScheme.primary
    val string = MaterialTheme.colorScheme.tertiary
    val comment = MaterialTheme.colorScheme.onSurfaceVariant
    val number = MaterialTheme.colorScheme.secondary
    val highlighted = remember(block.code, keyword) {
        highlightCode(block.code, keyword, string, comment, number)
    }
    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small)
            .padding(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                block.language.ifBlank { "code" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { clipboard.setText(AnnotatedString(block.code)) }) {
                Text(uiText("复制"), fontSize = 12.sp)
            }
        }
        SelectionContainer {
            Text(
                highlighted,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            )
        }
    }
}

@Composable
private fun TableBlock(block: MdBlock.Table, onOpenLink: (String) -> Unit) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val bodyStyle = MaterialTheme.typography.bodySmall
    val headerStyle = bodyStyle.copy(fontWeight = FontWeight.Bold)
    val columnCount = maxOf(block.header.size, block.rows.maxOfOrNull { it.size } ?: 0)
    val columnWidths = remember(block, bodyStyle, density) {
        List(columnCount) { column ->
            val widths = buildList {
                block.header.getOrNull(column)?.let { cell ->
                    add(textMeasurer.measure(AnnotatedString(cell), style = headerStyle).size.width)
                }
                block.rows.forEach { row ->
                    row.getOrNull(column)?.let { cell ->
                        add(textMeasurer.measure(AnnotatedString(cell), style = bodyStyle).size.width)
                    }
                }
            }
            val widestPx = widths.maxOrNull() ?: 0
            with(density) { widestPx.toDp() + 16.dp }.coerceIn(112.dp, 360.dp)
        }
    }
    Column(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm)) {
            block.header.forEachIndexed { index, cell ->
                Text(
                    cell,
                    fontWeight = FontWeight.Bold,
                    style = bodyStyle,
                    modifier = Modifier.width(columnWidths[index]),
                )
            }
        }
        block.rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(YaoSpacing.sm)) {
                row.forEachIndexed { index, cell ->
                    Box(Modifier.width(columnWidths.getOrElse(index) { 160.dp })) {
                        InlineText(cell, onOpenLink)
                    }
                }
            }
        }
    }
}

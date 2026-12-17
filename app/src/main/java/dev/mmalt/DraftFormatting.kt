package dev.mmalt

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

internal enum class DraftStyle(val glyph: String, val english: String, val russian: String) {
    Bold("B", "Bold", "Полужирный"),
    Italic("I", "Italic", "Курсив"),
    Strike("S", "Strikethrough", "Зачёркнутый"),
    Inline("<>", "Inline code", "Код в строке"),
    Link("↗", "Link", "Ссылка"),
    Quote("❞", "Quote", "Цитата"),
    List("• ≡", "Bullet list", "Маркированный список"),
    Numbered("1.", "Numbered list", "Нумерованный список"),
    Heading("H₂", "Heading", "Заголовок"),
    Block("{ }", "Code block", "Блок кода"),
}

// Keep the selection on the content, so another tap can undo the same operation.
// TextFieldValue offsets, including those around surrogate pairs, are UTF-16.
internal fun TextFieldValue.formatted(style: DraftStyle, destination: String = ""): TextFieldValue {
    val a = selection.min
    val b = selection.max
    val part = text.substring(a, b)
    if (style == DraftStyle.Bold || style == DraftStyle.Italic || style == DraftStyle.Strike) {
        val clean = part.trim()
        if (clean.isNotEmpty() && clean.length < part.length) {
            val start = a + part.indexOf(clean)
            val end = start + clean.length
            return copy(selection = if (selection.reversed) TextRange(end, start) else TextRange(start, end))
                .formatted(style)
        }
    }
    fun replace(start: Int, end: Int, body: String, left: Int, right: Int): TextFieldValue {
        val range = if (selection.reversed) TextRange(right, left) else TextRange(left, right)
        return TextFieldValue(text.replaceRange(start, end, body), range)
    }
    fun wrap(open: String, close: String = open): TextFieldValue {
        fun surrounds(left: String, right: String = left) =
            a >= left.length && text.startsWith(left, a - left.length) && text.startsWith(right, b)
        // Two stars mean bold alone. Italic toggles between **word** and ***word***.
        val boldOnly = style == DraftStyle.Italic && surrounds("**") && !surrounds("***")
        if (!boldOnly && surrounds(open, close)) {
            return replace(a - open.length, b + close.length, part, a - open.length, b - open.length)
        }
        return replace(a, b, open + part + close, a + open.length, b + open.length)
    }
    return when (style) {
        DraftStyle.Bold -> wrap("**")
        DraftStyle.Italic -> wrap("*")
        DraftStyle.Strike -> wrap("~~")
        DraftStyle.Link -> {
            val url = safeUrl(destination.trim())?.toString() ?: return this
            val title = part.ifBlank { url }.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
            val href = url.replace("(", "%28").replace(")", "%29")
            replace(a, b, "[$title]($href)", a + 1, a + 1 + title.length)
        }
        DraftStyle.Inline, DraftStyle.Block -> {
            val longest = Regex("`+").findAll(part).maxOfOrNull { it.value.length } ?: 0
            if (style == DraftStyle.Block) {
                val fence = "`".repeat(maxOf(3, longest + 1))
                val prefix = if (a > 0 && text[a - 1] != '\n') "\n" else ""
                val suffix = if (b < text.length && text[b] != '\n') "\n" else ""
                wrap("$prefix$fence\n", "\n$fence$suffix")
            } else {
                val marker = "`".repeat(longest + 1)
                val pad = if (part.startsWith('`') || part.endsWith('`')) " " else ""
                wrap(marker + pad, pad + marker)
            }
        }
        else -> {
            val start = text.lastIndexOf('\n', a - 1) + 1
            val end = if (b > a && text[b - 1] == '\n') b - 1
                else text.indexOf('\n', b).takeIf { it >= 0 } ?: text.length
            fun prefix(i: Int) = when (style) {
                DraftStyle.Heading -> "## "
                DraftStyle.Quote -> "> "
                DraftStyle.Numbered -> "${i + 1}. "
                else -> "- "
            }
            val lines = text.substring(start, end).split('\n')
            val remove = lines.indices.all { lines[it].startsWith(prefix(it)) }
            val content = lines.mapIndexed { i, line ->
                if (remove) line.drop(prefix(i).length) else prefix(i) + line
            }.joinToString("\n")
            val cursor = if (remove) maxOf(start, a - prefix(0).length) else a + prefix(0).length
            if (a == b) replace(start, end, content, cursor, cursor)
            else replace(start, end, content, start, start + content.length)
        }
    }
}

@Composable
internal fun FormatToggle(expanded: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val label = LocalStrings.current.channelText("Форматирование", "Formatting")
    IconToggleButton(checked = expanded, onCheckedChange = change, enabled = enabled,
        modifier = Modifier.testTag("format-toggle").semantics { contentDescription = label }) {
        Text("Aa", fontWeight = FontWeight.SemiBold, color = when {
            !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
            expanded -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        })
    }
}

@Composable
internal fun FormattingBar(value: TextFieldValue, change: (TextFieldValue) -> Unit) {
    val ui = LocalStrings.current
    var preview by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf<String?>(null) }
    // A fence inserted mid-line adds newlines. Distinguish them from existing
    // line breaks so that toggling it back restores the original selection.
    var block by remember { mutableStateOf<Pair<TextFieldValue, TextFieldValue>?>(null) }
    LaunchedEffect(value) { if (block?.second != value) block = null }
    val title = ui.channelText("Предпросмотр", "Preview")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("format-bar"),
        verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { preview = true }, enabled = value.text.isNotBlank(),
            modifier = Modifier.testTag("format-preview")) { Text(title) }
        for (entry in DraftStyle.entries) {
            val label = ui.channelText(entry.russian, entry.english)
            IconButton(onClick = {
                when (entry) {
                    DraftStyle.Link -> url = ""
                    DraftStyle.Block -> {
                        val undo = block?.takeIf { it.second == value }?.first
                        val next = undo ?: value.formatted(entry)
                        block = if (undo == null) value to next else null
                        change(next)
                    }
                    else -> change(value.formatted(entry))
                }
            }, modifier = Modifier.testTag("format-$entry").semantics { contentDescription = label }) {
                Text(entry.glyph, fontWeight = if (entry == DraftStyle.Bold) FontWeight.Black else FontWeight.Medium,
                    fontStyle = if (entry == DraftStyle.Italic) FontStyle.Italic else FontStyle.Normal,
                    textDecoration = if (entry == DraftStyle.Strike) TextDecoration.LineThrough else null,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
    if (preview) AlertDialog(onDismissRequest = { preview = false }, title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("draft-preview")) {
                MarkdownMessage(value.text)
            }
        },
        confirmButton = { TextButton(onClick = { preview = false }) { Text(ui.close) } },
    )
    val href = url ?: return
    AlertDialog(
        onDismissRequest = { url = null }, title = { Text(ui.channelText("Ссылка", "Link")) },
        text = {
            OutlinedTextField(href, { url = it }, label = { Text("URL") },
                placeholder = { Text("https://") }, singleLine = true, modifier = Modifier.testTag("format-url"))
        },
        confirmButton = {
            TextButton(onClick = { change(value.formatted(DraftStyle.Link, href)); url = null },
                enabled = safeUrl(href.trim()) != null) { Text(ui.channelText("Вставить", "Insert")) }
        },
        dismissButton = { TextButton(onClick = { url = null }) { Text(ui.cancel) } },
    )
}

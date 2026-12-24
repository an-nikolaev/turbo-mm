package dev.mmalt

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.TableCell

internal val LocalUsername = staticCompositionLocalOf { "" }

@Composable
private fun document(text: String): MarkdownDocument? {
    // Plain chat text needs no parser, extra worker, or second layout pass.
    val plain = remember(text) {
        text.length < 1024 && text.none { it in "*_`~@:#<>[]&|\\\n" } &&
            !text.contains(";)") && !text.contains(";-)") && !text.contains("x-d", ignoreCase = true) &&
            !text.startsWith("  ") && text.firstOrNull()?.let { it !in "-+" && !it.isDigit() } != false
    }
    if (plain) return null
    var result by remember(text) { mutableStateOf(cachedMarkdown(text)) }
    if (result == null) LaunchedEffect(text) {
        result = withContext(Dispatchers.Default) { readMarkdown(text) }
    }
    return result
}

@Composable
internal fun markdownPreview(text: String): String = document(text)?.preview ?: text

@Composable
internal fun ReactionPreview(text: String, fallback: String, modifier: Modifier = Modifier) {
    val parsed = document(text)
    val spans = remember(text, parsed, fallback) {
        val blocks = parsed?.blocks ?: listOf(MarkdownBlock.Body(listOf(MarkdownSpan(text))))
        reactionExcerpt(blocks).ifEmpty { listOf(MarkdownSpan(fallback)) }
    }
    // Resolve only emoji that reach the visible lines. Replacing a shortcode with a
    // smaller glyph can reveal another one, so allow the prefix to grow after layout.
    val firstEmoji = remember(spans) { spans.indexOfFirst { it.customEmoji != null } }
    var visibleEnd by remember(spans) { mutableIntStateOf(0) }
    val images = if (firstEmoji < 0) emptyMap() else inlineEmojis(remember(spans, visibleEnd) {
        var offset = 0
        spans.takeWhile { span ->
            val start = offset
            offset += span.text.length
            start < visibleEnd
        }
    })
    // The entire excerpt, including a link label, opens the original message.
    Text(styled(spans, interactive = false), modifier, maxLines = 3, overflow = TextOverflow.Ellipsis,
        inlineContent = images, style = MaterialTheme.typography.bodyMedium,
        onTextLayout = { result ->
            if (firstEmoji >= 0 && result.lineCount > 0) {
                val end = result.getLineEnd(result.lineCount - 1, visibleEnd = true)
                if (end > visibleEnd) visibleEnd = end
            }
        },
        color = MaterialTheme.colorScheme.onBackground)
}

// Keep link annotations when a channel announcement starts with a list or quote.
private fun MarkdownBlock.firstLine(): List<MarkdownSpan>? = when (this) {
    is MarkdownBlock.Body -> spans.takeIf { it.isNotEmpty() }
    is MarkdownBlock.Source -> listOf(MarkdownSpan(code, code = true))
    is MarkdownBlock.Quote -> blocks.firstNotNullOfOrNull { it.firstLine() }
    is MarkdownBlock.Items -> items.firstNotNullOfOrNull { row -> row.firstNotNullOfOrNull { it.firstLine() } }
    is MarkdownBlock.Grid -> rows.firstNotNullOfOrNull { row -> row.firstOrNull { it.spans.isNotEmpty() }?.spans }
    MarkdownBlock.Rule -> null
}

@Composable
internal fun MarkdownSingleLine(text: String) {
    val parsed = document(text)
    val spans = parsed?.blocks?.firstNotNullOfOrNull { it.firstLine() } ?: listOf(MarkdownSpan(parsed?.preview ?: text))
    MarkdownText(spans, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.bodyMedium,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun MarkdownMessage(text: String, edited: Boolean = false, preview: Boolean = false) {
    val parsed = document(text)
    val colors = MaterialTheme.colorScheme
    val body: @Composable () -> Unit = {
        if (parsed == null) {
            Text(if (preview) text.foldPrefix() else text, color = colors.onBackground, style = MaterialTheme.typography.bodyLarge)
        } else MarkdownBlocks(if (preview) remember(parsed) { parsed.blocks.foldBlocks() } else parsed.blocks)
    }
    if (text.isNotEmpty()) {
        if (LocalPostActions.current == null) SelectionContainer { body() } else body()
    }
    if (edited) Text(LocalStrings.current.edited, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun MarkdownText(
    spans: List<MarkdownSpan>, modifier: Modifier = Modifier, color: Color, style: TextStyle,
    fontWeight: FontWeight? = null, textAlign: TextAlign? = null, maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val hasLinks = remember(spans) { spans.any { it.link != null && it.chatLink == null } }
    val visit = if (hasLinks) rememberReviewedLink(spans) else null
    val hit = if (hasLinks) remember(spans) { MarkdownHitTest() } else null
    val target = if (hit == null || visit == null) modifier else {
        val inspect = { url: String -> visit(url, LinkAction.Inspect) }
        modifier.inspectMarkdownLink(hit, inspect).reviewLinkAction(spans, inspect)
    }
    Text(styled(spans, visit = visit), target, color = color, style = style, fontWeight = fontWeight,
        inlineContent = inlineEmojis(spans), textAlign = textAlign, maxLines = maxLines, overflow = overflow,
        onTextLayout = { result -> hit?.layout = result })
}

@Composable
private fun Modifier.reviewLinkAction(spans: List<MarkdownSpan>, inspect: (String) -> Unit): Modifier {
    val ui = LocalStrings.current
    val label = ui.channelText("Проверить адрес ссылки", "Inspect link address")
    // One action per text block, even for a long list of links or a link split by formatting.
    var choices by remember(spans) { mutableStateOf(emptyList<String>()) }
    val links = choices
    if (links.isNotEmpty()) {
        val dismiss = { choices = emptyList() }
        AlertDialog(onDismissRequest = dismiss, title = { Text(label) }, text = {
            LazyColumn {
                items(links.size) { index ->
                    val url = links[index]
                    TextButton({ dismiss(); inspect(url) }, Modifier.fillMaxWidth()) {
                        Text("${index + 1}. ${safeUrl(url)?.host}")
                    }
                }
            }
        }, confirmButton = { TextButton(dismiss) { Text(ui.close) } })
    }
    return semantics {
        customActions = listOf(CustomAccessibilityAction(label) {
            val urls = spans.mapNotNull { if (it.chatLink == null) it.link else null }.distinct()
            if (urls.size == 1) inspect(urls.first()) else choices = urls
            true
        })
    }
}

@Composable
private fun styled(
    spans: List<MarkdownSpan>, interactive: Boolean = true,
    visit: ((String, LinkAction) -> Unit)? = null,
): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    val codeBackground = colors.onBackground.copy(alpha = .085f)
    val username = LocalUsername.current
    val onChatLink = if (interactive) LocalChatLink.current else null
    val people = if (interactive) LocalPeople.current else null
    return remember(spans, accent, codeBackground, username, onChatLink, people, visit) {
        annotatedMarkdown(spans, accent, codeBackground, username, onChatLink, people?.let { it::mention }, visit)
    }
}

// A pasted wall of shortcodes should not launch thousands of image compositions.
private const val MAX_INLINE_EMOJI = 64

@Composable
private fun inlineEmojis(spans: List<MarkdownSpan>): Map<String, InlineTextContent> {
    val names = remember(spans) {
        spans.asSequence().mapNotNull { it.customEmoji }.take(MAX_INLINE_EMOJI).distinct().toList()
    }
    if (names.isEmpty()) return emptyMap()
    val index = LocalCustomEmoji.current
    val images = mutableMapOf<String, InlineTextContent>()
    for (name in names) {
        val id = index[name] ?: continue
        val image = emojiImage(id) ?: continue
        images[name] = remember(name, id, image) {
            InlineTextContent(Placeholder(1.35.em, 1.2.em, PlaceholderVerticalAlign.TextCenter)) {
                MessageEmoji(id, image, Modifier.fillMaxSize().testTag("custom-emoji-$name"))
            }
        }
    }
    return images
}

internal fun annotatedMarkdown(
    spans: List<MarkdownSpan>, accent: Color, codeBackground: Color, username: String,
    onChatLink: ((ChatLink) -> Unit)? = {},
    onMention: ((String) -> Unit)? = null,
    visit: ((String, LinkAction) -> Unit)? = null,
): AnnotatedString = buildAnnotatedString {
    var emojiCount = 0
    for (run in spans) {
        val start = length
        // Keep the literal code available for copying and offline fallback.
        if (run.customEmoji != null && emojiCount++ < MAX_INLINE_EMOJI) appendInlineContent(run.customEmoji, run.text)
        else append(run.text)
        if (length == start) continue
        val self = run.mention && username.isNotBlank() &&
            run.text.drop(1).equals(username.removePrefix("@"), ignoreCase = true)
        addStyle(
            SpanStyle(
                fontWeight = when {
                    run.bold || self -> FontWeight.Bold
                    run.mention -> FontWeight.Medium
                    else -> null
                },
                color = if (run.mention || run.link != null || run.chatLink != null) accent else Color.Unspecified,
                fontStyle = if (run.italic) FontStyle.Italic else null,
                textDecoration = if (run.strike) TextDecoration.LineThrough else null,
                fontFamily = if (run.code) FontFamily.Monospace else null,
                background = when {
                    self -> accent.copy(alpha = .18f)
                    run.code -> codeBackground
                    else -> Color.Unspecified
                },
            ), start, length,
        )
        val target = run.chatLink
        if (onChatLink != null && (target != null || run.link != null)) {
            val styles = TextLinkStyles(style = SpanStyle(color = accent, textDecoration = TextDecoration.Underline))
            if (target != null) {
                addLink(LinkAnnotation.Clickable(run.text, styles) { onChatLink(target) }, start, length)
            } else if (run.link != null) {
                addLink(LinkAnnotation.Url(run.link, styles) {
                    visit?.invoke(run.link, if (run.confirmLink) LinkAction.Confirm else LinkAction.Open)
                }, start, length)
            }
        } else if (run.mention && onMention != null) {
            val login = run.text.drop(1).lowercase()
            if (login.isPersonalUsername()) {
                addLink(LinkAnnotation.Clickable(run.text) { onMention(login) }, start, length)
            }
        }
    }
}

@Composable
private fun MarkdownBlocks(blocks: List<MarkdownBlock>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (block in blocks) when (block) {
            is MarkdownBlock.Body -> {
                val style = when (block.heading) {
                    0 -> type.bodyLarge
                    1 -> type.headlineSmall
                    2 -> type.titleLarge
                    3 -> type.titleMedium
                    else -> type.bodyLarge
                }
                MarkdownText(block.spans, color = colors.onBackground, style = style,
                    fontWeight = if (block.heading > 0) FontWeight.Bold else null)
            }
            is MarkdownBlock.Source -> CodePanel(block)
            is MarkdownBlock.Quote -> {
                val bar = colors.primary.copy(alpha = .65f)
                MarkdownBlocks(block.blocks, Modifier.fillMaxWidth().testTag("markdown-quote")
                    .drawBehind { drawRect(bar, size = Size(3.dp.toPx(), size.height)) }
                    .background(colors.primary.copy(alpha = .055f)).padding(horizontal = 12.dp, vertical = 6.dp))
            }
            is MarkdownBlock.Grid -> MarkdownTable(block)
            is MarkdownBlock.Items -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                block.items.forEachIndexed { index, item ->
                    Row {
                        Text(block.start?.let { "${it + index}." } ?: "•",
                            Modifier.widthIn(min = 18.dp).padding(end = 6.dp),
                            style = type.bodyLarge, color = colors.primary)
                        MarkdownBlocks(item, Modifier.weight(1f))
                    }
                }
            }
            MarkdownBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 5.dp))
        }
    }
}

@Composable
private fun CodePanel(block: MarkdownBlock.Source) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("markdown-code")
        .background(colors.onBackground.copy(alpha = .07f), RoundedCornerShape(9.dp)).padding(10.dp)) {
        if (block.language.isNotBlank()) {
            Text(block.language, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.height(4.dp))
        }
        Text(
            block.code, modifier = Modifier.horizontalScroll(rememberScrollState()).widthIn(max = 1800.dp),
            color = colors.onBackground, fontSize = 14.sp, lineHeight = 20.sp, fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun MarkdownTable(block: MarkdownBlock.Grid) {
    val colors = MaterialTheme.colorScheme
    val widths = remember(block) {
        List(block.rows.maxOfOrNull { it.size } ?: 0) { column ->
            val chars = block.rows.maxOf { row -> row.getOrNull(column)?.spans?.sumOf { it.text.length } ?: 0 }
            (chars * 9 + 24).coerceIn(84, 224).dp
        }
    }
    Column(Modifier.testTag("markdown-table").clip(RoundedCornerShape(8.dp))
        .horizontalScroll(rememberScrollState())) {
        block.rows.forEachIndexed { index, cells ->
            val tint = if (index == 0) colors.primary.copy(alpha = .12f)
                else colors.onBackground.copy(alpha = if (index % 2 == 0) .065f else .035f)
            Row(Modifier.background(tint)) {
                cells.forEachIndexed { column, cell ->
                    val alignment = when (cell.alignment) {
                        TableCell.Alignment.CENTER -> TextAlign.Center
                        TableCell.Alignment.RIGHT -> TextAlign.End
                        else -> TextAlign.Start
                    }
                    MarkdownText(cell.spans, Modifier.width(widths[column]).padding(8.dp),
                        color = colors.onBackground, style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (index == 0) FontWeight.Bold else null, textAlign = alignment)
                }
            }
        }
    }
}

// A whole-label destination takes priority over links in its untrusted display text.
// Keep styling and emoji without building a Markdown link from interpolated strings.
@Composable
internal fun MarkdownCardLabel(
    text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, wholeLink: Boolean = false,
    external: String? = null,
) {
    val parsed = document(text)
    val spans = remember(parsed, text, wholeLink, external) {
        val runs = (parsed?.blocks?.singleOrNull() as? MarkdownBlock.Body)?.spans ?: listOf(MarkdownSpan(text))
        if (!wholeLink) runs else {
            val confirm = external != null && needsLinkConfirmation(runs.joinToString("") { it.text }, external)
            runs.map { it.copy(text = it.text.withoutBidiControls(), link = external, chatLink = null,
                mention = false, confirmLink = confirm) }
        }
    }
    MarkdownText(spans, modifier, color = color, style = style)
}

package dev.mmalt

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.*
import org.commonmark.parser.Parser

// The cache is independent of the current account's username, font scale and day/night palette.
internal data class MarkdownSpan(
    val text: String = "",
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val mention: Boolean = false,
    val link: String? = null,
    val chatLink: ChatLink? = null,
    val customEmoji: String? = null,
    val confirmLink: Boolean = false,
)

internal sealed interface MarkdownBlock {
    data class Body(val spans: List<MarkdownSpan>, val heading: Int = 0) : MarkdownBlock
    data class Source(val code: String, val language: String = "") : MarkdownBlock
    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock
    data class Items(val start: Int?, val items: List<List<MarkdownBlock>>) : MarkdownBlock
    data class Grid(val rows: List<List<Cell>>) : MarkdownBlock
    data class Cell(val spans: List<MarkdownSpan>, val alignment: TableCell.Alignment?)
    data object Rule : MarkdownBlock
}

internal class MarkdownDocument(val blocks: List<MarkdownBlock>, val preview: String, val postLinks: List<String>)

private val parser by lazy {
    Parser.builder().extensions(listOf(
        TablesExtension.create(), StrikethroughExtension.builder().requireTwoTildes(true).build(),
    )).build()
}

// These are display aliases, independent of the server's custom emoji catalog.
private val emoticons = mapOf(
    ":)" to "🙂", ":-)" to "🙂", ";)" to "😉", ";-)" to "😉",
    ":o" to "😮", ":-o" to "😱", ":]" to "😏", ":-]" to "😏",
    ":d" to "😄", ":-d" to "😄", "x-d" to "😝", ":p" to "😛", ":-p" to "😛",
    ":[" to "😡", ":-[" to "😡", ":@" to "😡", ":-@" to "😡",
    ":(" to "🙁", ":-(" to "🙁", ":'(" to "😢", ":'-(" to "😢",
    ":’(" to "😢", ":’-(" to "😢", ":`(" to "😢", ":`-(" to "😢",
    ":/" to "😕", ":-/" to "😕", ":s" to "😖", ":-s" to "😖",
    ":|" to "😐", ":-|" to "😐", ":$" to "😳", ":-$" to "😳",
    ":-x" to "😷", "<3" to "❤️", "</3" to "💔",
)
private val emoticonPattern = emoticons.keys.joinToString("|") { Regex.escape(it) }
private val longestEmoticon = emoticons.keys.maxOf { it.length }
private val inlineToken = Regex(
    """${webLink.pattern}|(?<![\p{L}\p{N}._+@/-])@$MENTION_USERNAME(?![\p{L}\p{N}._@-])|:[a-z0-9_+-]{1,128}:""" +
        """|(?<![\p{L}\p{N}_/~@-])~$CHANNEL_SLUG(?![\p{L}\p{N}_~-])""" +
        """|(?=[:;x<])(?<!\S)(?:$emoticonPattern)(?=$|[\s?])""",
    RegexOption.IGNORE_CASE,
)
private val spaces = Regex("""\s+""")

private fun emoji(shortcode: String): String = when (shortcode) {
    ":melting_face:" -> "🫠"
    ":saluting_face:" -> "🫡"
    ":face_with_tears_of_joy:" -> "😂"
    else -> EmojiCatalog.label(shortcode.substring(1, shortcode.lastIndex))
}

internal fun safeUrl(value: String): HttpUrl? {
    if (!value.startsWith("https://", true) && !value.startsWith("http://", true)) return null
    if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' || it.isBidiControl() }) return null
    val url = value.toHttpUrlOrNull() ?: return null
    return url.takeIf { it.username.isEmpty() && it.password.isEmpty() }
}

private fun MarkdownSpan.withDestination(value: String): MarkdownSpan {
    if (channelTarget.matches(value)) return copy(chatLink = ChatLink.Channel(value.drop(1).lowercase()))
    val relative = value.startsWith('/') && !value.startsWith("//")
    val url = siteLink(value) ?: return this
    val internal = url.chatLink()
    return when {
        internal != null -> copy(chatLink = internal)
        relative -> this
        else -> copy(link = url.toString())
    }
}

private fun trimUrl(raw: String): String {
    val url = raw.trimEnd('.', ',', '!', '?', ';', ':', ']', '}', '»')
    val unmatched = (url.count { it == ')' } - url.count { it == '(' }).coerceAtLeast(0)
    return url.dropLast(minOf(unmatched, url.length - url.trimEnd(')').length))
}

private fun MutableList<MarkdownSpan>.inlineText(text: String, style: MarkdownSpan, inLink: Boolean) {
    var start = 0
    for (match in inlineToken.findAll(text)) {
        val value = match.value
        val face = if (value.length <= longestEmoticon) emoticons[value.lowercase()] else null
        if (face != null && inLink) continue
        if (start < match.range.first) add(style.copy(text = text.substring(start, match.range.first)))
        start = match.range.last + 1
        if (face != null) {
            add(style.copy(text = face))
            continue
        }
        val token = when (value.first()) {
            ':' -> {
                val glyph = emoji(value)
                // The per-account catalog may arrive after this document is parsed.
                val name = if (glyph == value && !inLink) value.substring(1, value.lastIndex) else null
                style.copy(text = glyph, customEmoji = name)
            }
            '@' -> style.copy(text = value.trimEnd('.'), mention = !inLink)
            '~' -> if (inLink) style.copy(text = value)
                else style.copy(text = value, chatLink = ChatLink.Channel(value.drop(1).lowercase()))
            else -> if (inLink) style.copy(text = value) else {
                val url = trimUrl(value)
                style.copy(text = url).withDestination(url)
            }
        }
        add(token)
        if (value.first() != ':' && token.text.length < value.length) add(style.copy(text = value.drop(token.text.length)))
    }
    if (start < text.length) add(style.copy(text = text.substring(start)))
}

private fun Node.children() = generateSequence(firstChild) { it.next }

// Limit layout size and recursion for unusually large posts. Unsupported or excessive input
// still renders as selectable text, without ever executing HTML or fetching external content.
private class MarkdownReader {
    private var remaining = 1200

    private fun visit(depth: Int) {
        require(--remaining >= 0 && depth <= 24)
    }

    private fun spans(node: Node): List<MarkdownSpan> = buildList {
        fun appendChildren(parent: Node, style: MarkdownSpan, depth: Int, inLink: Boolean) {
            for (n in parent.children()) {
                visit(depth)
                when (n) {
                    is Text -> inlineText(n.literal, style, inLink)
                    is Code -> add(style.copy(text = n.literal, code = true))
                    is SoftLineBreak, is HardLineBreak -> add(style.copy(text = "\n"))
                    is Link -> {
                        val start = size
                        val target = style.withDestination(n.destination)
                        appendChildren(n, target, depth + 1, true)
                        // A single visible hostname can span several bold, italic or code runs.
                        if (target.link != null) {
                            val label = subList(start, size).joinToString("") { it.text }
                            if (needsLinkConfirmation(label, target.link)) {
                                for (i in start until size) this[i] = this[i].copy(confirmLink = true)
                            }
                        }
                    }
                    is Image -> {
                        // Use the alt text only. Network images come exclusively from authenticated attachments.
                        if (n.firstChild == null) add(style.copy(text = "🖼", italic = true))
                        else appendChildren(n, style.copy(italic = true), depth + 1, true)
                    }
                    is Emphasis -> appendChildren(n, style.copy(italic = true), depth + 1, inLink)
                    is StrongEmphasis -> appendChildren(n, style.copy(bold = true), depth + 1, inLink)
                    is Strikethrough -> appendChildren(n, style.copy(strike = true), depth + 1, inLink)
                    is HtmlInline -> add(style.copy(text = n.literal))
                    else -> appendChildren(n, style, depth + 1, inLink)
                }
            }
        }
        appendChildren(node, MarkdownSpan(), 0, false)
        // A direction override before a link can reorder its label too. Clean only
        // this displayed paragraph, leaving the original message and emoji intact.
        if (any { it.link != null || it.chatLink != null } && any { it.text.any(Char::isBidiControl) }) {
            for (i in indices) {
                val span = this[i]
                this[i] = span.copy(text = span.text.withoutBidiControls(), confirmLink = span.link != null)
            }
        }
    }

    fun blocks(parent: Node, depth: Int = 0): List<MarkdownBlock> = parent.children().map { n ->
        visit(depth)
        when (n) {
            is Heading -> MarkdownBlock.Body(spans(n), n.level)
            is FencedCodeBlock -> MarkdownBlock.Source(n.literal.removeSuffix("\n"), n.info.orEmpty().substringBefore(' ').take(32))
            is IndentedCodeBlock -> MarkdownBlock.Source(n.literal.removeSuffix("\n"))
            is HtmlBlock -> MarkdownBlock.Source(n.literal)
            is BlockQuote -> MarkdownBlock.Quote(blocks(n, depth + 1))
            is ListBlock -> MarkdownBlock.Items((n as? OrderedList)?.markerStartNumber,
                n.children().map { blocks(it, depth + 1) }.toList())
            is TableBlock -> MarkdownBlock.Grid(n.children().flatMap { it.children() }.map { row ->
                row.children().filterIsInstance<TableCell>().map { cell ->
                    visit(depth)
                    MarkdownBlock.Cell(spans(cell), cell.alignment)
                }.toList()
            }.toList())
            is ThematicBreak -> MarkdownBlock.Rule
            else -> MarkdownBlock.Body(spans(n))
        }
    }.toList()
}

private fun MarkdownBlock.summary(): String = when (this) {
    is MarkdownBlock.Body -> spans.joinToString("") { it.text }
    is MarkdownBlock.Source -> code
    is MarkdownBlock.Items -> items.joinToString(" ") { it.joinToString(" ") { row -> row.summary() } }
    is MarkdownBlock.Quote -> blocks.joinToString(" ") { it.summary() }
    is MarkdownBlock.Grid -> rows.flatten().joinToString(" · ") { cell -> cell.spans.joinToString("") { it.text } }
    MarkdownBlock.Rule -> ""
}

private fun parseMarkdown(text: String): MarkdownDocument {
    val literal = { listOf(MarkdownBlock.Body(listOf(MarkdownSpan(text)))) }
    val blocks = if (text.length > 65_536) literal() else try {
        MarkdownReader().blocks(parser.parse(text)).ifEmpty(literal)
    } catch (_: RuntimeException) {
        literal()
    }
    val preview = blocks.joinToString(" ") { it.summary() }.take(512).replace(spaces, " ").trim()
    val postLinks = if (mayContainPostPreview(text)) postLinkIds(blocks) else emptyList()
    return MarkdownDocument(blocks, preview, postLinks)
}

private val cache = LinkedHashMap<String, MarkdownDocument>(64, .75f, true)
// Parsing decides if a URL is an internal permalink. Never reuse that decision on another server.
private var cacheOrigin = serverOrigin
private var chars = 0
private var generation = 0L

internal fun clearMarkdownCache() = synchronized(cache) {
    generation++
    cache.clear()
    chars = 0
}

internal fun cachedMarkdown(text: String): MarkdownDocument? = synchronized(cache) {
    if (cacheOrigin == serverOrigin) cache[text] else null
}

internal fun readMarkdown(text: String): MarkdownDocument {
    val origin = serverOrigin
    val epoch = synchronized(cache) {
        if (cacheOrigin != origin) {
            clearMarkdownCache()
            cacheOrigin = origin
        }
        cache[text]?.let { return it }
        generation
    }
    val parsed = parseMarkdown(text)
    synchronized(cache) {
        if (generation != epoch || origin !== serverOrigin || text.length > 65_536) return parsed
        cache[text]?.let { return it }
        cache[text] = parsed
        chars += text.length
        while (cache.size > 192 || chars > 192 * 1024) {
            val oldest = cache.keys.first()
            chars -= oldest.length
            cache.remove(oldest)
        }
    }
    return parsed
}

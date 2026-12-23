package dev.mmalt

internal const val FOLD_CHARS = 4096

// Keep a margin beyond the ten visible lines. The raw post, search and clipboard stay intact.
internal fun String.foldPrefix(maxChars: Int = FOLD_CHARS, maxBreaks: Int = 16): String {
    var lines = 0
    for (i in indices) {
        if (this[i] == '\n' && ++lines == maxBreaks) return substring(0, i)
        if (i == maxChars) return substring(0, if (this[i].isLowSurrogate()) i - 1 else i)
    }
    return this
}

internal fun List<MarkdownBlock>.foldBlocks(): List<MarkdownBlock> = take(16).map { block ->
    when (block) {
        is MarkdownBlock.Body -> {
            val spans = buildList {
                var chars = 0
                var breaks = 0
                for (span in block.spans) {
                    val text = span.text
                    val part = if (span.link == null && span.chatLink == null && span.customEmoji == null && !span.mention)
                        text.foldPrefix(FOLD_CHARS - chars, 16 - breaks) else text
                    if (part.isEmpty() && text.isNotEmpty()) break
                    add(if (part === text) span else span.copy(text = part))
                    chars += part.length
                    breaks += part.count { it == '\n' }
                    if (text !== part || chars >= FOLD_CHARS || breaks >= 16) break
                }
            }
            block.copy(spans = spans)
        }
        is MarkdownBlock.Source -> block.copy(code = block.code.foldPrefix())
        is MarkdownBlock.Quote -> block.copy(blocks = block.blocks.foldBlocks())
        is MarkdownBlock.Items -> block.copy(items = block.items.take(16).map { it.foldBlocks() })
        is MarkdownBlock.Grid -> block.copy(rows = block.rows.take(16))
        MarkdownBlock.Rule -> block
    }
}

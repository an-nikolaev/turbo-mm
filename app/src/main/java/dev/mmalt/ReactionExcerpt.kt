package dev.mmalt

// Keep block structure recognizable in a single Text with a shared three-line limit.
private fun List<MarkdownBlock>.excerptSpans(): Sequence<MarkdownSpan> = sequence {
    for (block in this@excerptSpans) {
        when (block) {
            is MarkdownBlock.Body -> for (span in block.spans) {
                yield(if (block.heading > 0) span.copy(bold = true) else span)
            }
            is MarkdownBlock.Source -> yield(MarkdownSpan(block.code, code = true))
            is MarkdownBlock.Quote -> {
                yield(MarkdownSpan("❯ "))
                yieldAll(block.blocks.excerptSpans())
            }
            is MarkdownBlock.Items -> for ((i, item) in block.items.withIndex()) {
                yield(MarkdownSpan(block.start?.let { "${it + i}. " } ?: "• "))
                yieldAll(item.excerptSpans())
            }
            is MarkdownBlock.Grid -> for (row in block.rows) {
                for ((i, cell) in row.withIndex()) {
                    if (i > 0) yield(MarkdownSpan(" · "))
                    yieldAll(cell.spans)
                }
                yield(MarkdownSpan(" "))
            }
            MarkdownBlock.Rule -> Unit
        }
        yield(MarkdownSpan(" "))
    }
}

// Bound layout work before measuring. Only add an ellipsis if real content was omitted.
internal fun reactionExcerpt(blocks: List<MarkdownBlock>): List<MarkdownSpan> = buildList {
    var left = 512
    var space = false
    for (span in blocks.excerptSpans()) {
        val text = span.text
        var index = 0
        val part = StringBuilder()
        while (index < text.length) {
            if (text[index].isWhitespace()) {
                space = isNotEmpty() || part.isNotEmpty()
                index++
                continue
            }
            val width = Character.charCount(text.codePointAt(index))
            val required = if (span.customEmoji != null) text.length - index else width
            if (left < required + (if (space) 1 else 0)) {
                if (part.isNotEmpty()) add(span.copy(text = part.toString()))
                add(MarkdownSpan("…"))
                return@buildList
            }
            if (space) {
                if (part.isEmpty()) add(MarkdownSpan(" ")) else part.append(' ')
                left--
                space = false
            }
            part.append(text, index, index + width)
            left -= width
            index += width
        }
        if (part.isNotEmpty()) add(if (part.length == text.length) span else span.copy(text = part.toString()))
    }
}

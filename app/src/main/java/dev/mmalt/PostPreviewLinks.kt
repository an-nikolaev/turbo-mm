package dev.mmalt

private const val MAX_POST_PREVIEWS = 3

// Short-circuit plain messages before launching a parser job. A Markdown destination
// may also contain URL escapes, HTML entities, or backslash-escaped punctuation.
internal fun mayContainPostPreview(text: String): Boolean =
    text.length in 30..65_536 && ("/pl/" in text || '&' in text ||
        '/' in text && ('%' in text || '\\' in text))

internal fun postPreviewIds(text: String, selfId: String): List<String> {
    if (!mayContainPostPreview(text)) return emptyList()
    val origin = serverOrigin
    val document = readMarkdown(text)
    return if (origin === serverOrigin) document.postPreviewIds(selfId) else emptyList()
}

internal fun MarkdownDocument.postPreviewIds(selfId: String): List<String> =
    postLinks.filterNot { it == selfId }.take(MAX_POST_PREVIEWS)

// Store one spare destination because the same Markdown may appear in different
// messages. Exclude self only when rendering the particular source message.
internal fun postLinkIds(blocks: List<MarkdownBlock>): List<String> {
    val limit = MAX_POST_PREVIEWS + 1
    val ids = ArrayList<String>(limit)
    fun collect(spans: List<MarkdownSpan>): Boolean {
        for (span in spans) {
            val id = (span.chatLink as? ChatLink.Post)?.id ?: continue
            if (span.code || span.text.isBlank() || id in ids) continue
            ids.add(id)
            if (ids.size == limit) return true
        }
        return false
    }
    fun visit(blocks: List<MarkdownBlock>): Boolean = blocks.any { block ->
        when (block) {
            is MarkdownBlock.Body -> collect(block.spans)
            is MarkdownBlock.Quote -> visit(block.blocks)
            is MarkdownBlock.Items -> block.items.any { visit(it) }
            is MarkdownBlock.Grid -> block.rows.any { row -> row.any { collect(it.spans) } }
            is MarkdownBlock.Source, MarkdownBlock.Rule -> false
        }
    }
    visit(blocks)
    return ids
}

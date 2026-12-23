package dev.mmalt

import org.junit.Assert.*
import org.junit.Test

class FoldPreviewTest {
    @Test fun keepsMarkupAndCountsBreaksAcrossRuns() {
        val source = "[docs](https://docs.example.org/page)\n" + "line-0123\n".repeat(500)
        val doc = readMarkdown(source)
        val first = doc.blocks.foldBlocks().first() as MarkdownBlock.Body
        assertEquals("https://docs.example.org/page", first.spans.first().link)
        assertEquals(16, first.spans.joinToString("") { it.text }.lines().size)
        assertTrue((doc.blocks.first() as MarkdownBlock.Body).spans.size > first.spans.size)
    }

    @Test fun hugeLogsOnlyLayOutAPrefixAndNeverSplitASurrogatePair() {
        val raw = "x".repeat(FOLD_CHARS - 1) + "🚀" + "y".repeat(70_000)
        assertEquals("x".repeat(FOLD_CHARS - 1), raw.foldPrefix())
        val code = MarkdownBlock.Source("line\n".repeat(10_000), "log")
        assertEquals(16, (listOf(code).foldBlocks().single() as MarkdownBlock.Source).code.lines().size)
        assertEquals(50_000, code.code.length)
    }
}

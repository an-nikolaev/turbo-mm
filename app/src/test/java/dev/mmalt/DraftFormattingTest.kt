package dev.mmalt

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Test

class DraftFormattingTest {
    @Test fun selectedTextIsReversibleAndKeepsSelectionDirection() {
        val start = TextFieldValue("а😊бы", TextRange(4, 1))
        val bold = start.formatted(DraftStyle.Bold)
        assertEquals(TextFieldValue("а**😊б**ы", TextRange(6, 3)), bold)
        assertEquals(start, bold.formatted(DraftStyle.Bold))
        assertEquals(TextFieldValue("~~~~", TextRange(2)),
            TextFieldValue().formatted(DraftStyle.Strike))
        assertEquals("x*a*y", TextFieldValue("xay", TextRange(1, 2)).formatted(DraftStyle.Italic).text)
        assertEquals(" **слово** ", TextFieldValue(" слово ", TextRange(0, 7)).formatted(DraftStyle.Bold).text)
    }

    @Test fun linesExcludeNextUnselectedRowAndKeepCursorWhenToggled() {
        val lines = TextFieldValue("1\n2\n3", TextRange(0, 4))
        val result = lines.formatted(DraftStyle.Numbered)
        assertEquals("1. 1\n2. 2\n3", result.text)
        assertEquals(lines.text, result.formatted(DraftStyle.Numbered).text)
        val end = TextFieldValue("один\n", TextRange(5))
        val quote = end.formatted(DraftStyle.Quote)
        assertEquals(TextFieldValue("один\n> ", TextRange(7)), quote)
        assertEquals(end, quote.formatted(DraftStyle.Quote))
        assertEquals("## ", TextFieldValue().formatted(DraftStyle.Heading).text)
        assertEquals("- 1\n- 2\n3", lines.formatted(DraftStyle.List).text)
    }

    @Test fun codeDelimitersAndSafeLinks() {
        val line = TextFieldValue("a`b", TextRange(0, 3))
        assertEquals("``a`b``", line.formatted(DraftStyle.Inline).text)
        assertEquals("````\n```\n````", TextFieldValue("```", TextRange(0, 3)).formatted(DraftStyle.Block).text)
        val link = TextFieldValue("a]b", TextRange(0, 3))
        assertEquals(link, link.formatted(DraftStyle.Link, "javascript:alert(1)"))
        assertEquals("[a\\]b](https://example.org/%28a%29)", link.formatted(DraftStyle.Link, "https://example.org/(a)").text)
    }
}

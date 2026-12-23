package dev.mmalt

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class EmojiPrefixTest {
    private fun prefix(text: String, position: Int = text.length) =
        emojiPrefix(TextFieldValue(text, TextRange(position)))

    @Test fun replacesOnlyTokenAtCaretAndRetainsWholeDraft() {
        val text = "🙂 привет, :взху! ещё текст"
        val token = prefix(text, text.indexOf('!'))!!
        assertEquals("взху", token.query)
        val selected = token.replace(text, ":vzhuh:")
        assertEquals("🙂 привет, :vzhuh:! ещё текст", selected.text)
        assertEquals(TextRange(selected.text.indexOf('!')), selected.selection)
        assertNull(emojiPrefix(selected))
        val existing = "foo :vzxx: bar"
        val middle = prefix(existing, existing.indexOf("xx"))!!
        assertEquals("vz", middle.query)
        assertEquals("foo :vzhuh: bar", middle.replace(existing, ":vzhuh:").text)
    }

    @Test fun colonNeedsAnActiveStandaloneToken() {
        for (text in listOf("12:12", "http://example.org:8000", "x/:foo", "\\:name", "foo:", ":",
            ":vzhuh:", ":a b", "text:foo", ":" + "a".repeat(129))) {
            assertNull(text, prefix(text))
        }
        assertNull(emojiPrefix(TextFieldValue(":vzhu", TextRange(1, 5))))
        assertEquals("+1", prefix(":+1")?.query)
        assertEquals("vzhu", prefix(":one::vzhu")?.query)
        assertEquals("взху", prefix("тест\n:взху")?.query)
        assertEquals("Some_Name-2", prefix("(:Some_Name-2")?.query)
        val longName = "man_and_woman_holding_hands_medium_light_skin_tone_medium_dark_skin_tone"
        assertEquals(longName, prefix(":$longName")?.query)
    }

    @Test fun markdownKeepsUnknownNamesSeparateFromCodeAndLinks() {
        val line = "**:vzhuh:** :rocket: `:vzhuh:` [:vzhuh:](https://example.org) https://example.org/:vzhuh:"
        val parsed = readMarkdown(line)
        val spans = (parsed.blocks.single() as MarkdownBlock.Body).spans
        val custom = spans.single { it.customEmoji != null }
        assertTrue(custom.bold)
        assertEquals("vzhuh", custom.customEmoji)
        assertEquals(":vzhuh:", custom.text)
        assertTrue(parsed.preview.startsWith(":vzhuh: 🚀"))
    }
}

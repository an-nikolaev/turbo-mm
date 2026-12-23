package dev.mmalt

import org.commonmark.ext.gfm.tables.TableCell
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
    @After fun clear() = clearMarkdownCache()

    private fun spans(text: String) = (readMarkdown(text).blocks.single() as MarkdownBlock.Body).spans

    @Test fun nestedInlineStylesAndCodeStayDistinct() {
        val rows = spans("**важно и *срочно*** ~~старое~~ `@alex :smile: **сырой**`")
        assertTrue(rows.any { it.bold && !it.italic && it.text.startsWith("важно") })
        assertTrue(rows.any { it.bold && it.italic && it.text == "срочно" })
        assertTrue(rows.any { it.strike && it.text == "старое" })
        assertEquals(MarkdownSpan("@alex :smile: **сырой**", code = true), rows.last())
    }

    @Test fun aliasesMentionsAndBareUrlsAreTokenizedWithoutChangingUnknownCodes() {
        val text = "user@example.org @alex.test. @all :+1: :rocket: :unknown_team_emoji: (https://example.org/a(b))."
        val tokens = spans(text)
        assertEquals(listOf("@alex.test", "@all"), tokens.filter { it.mention }.map { it.text })
        assertEquals(listOf("https://example.org/a(b)"), tokens.mapNotNull { it.link })
        assertEquals(text.replace(":+1:", "👍").replace(":rocket:", "🚀"), readMarkdown(text).preview)
    }

    @Test fun mattermostShortcodesRenderInPreviewsIncludingLongNamesAndKeepCodeLiteral() {
        val couple = "man_and_woman_holding_hands_medium_light_skin_tone_medium_dark_skin_tone"
        val text = ":smiling_face_with_tear: :ninja: :thumbsup: :$couple: `:ninja:` :team_only:"
        assertEquals("🥲 🥷 👍 👩🏼‍🤝‍👨🏾 :ninja: :team_only:", readMarkdown(text).preview)
        assertEquals(listOf("team_only"), spans(text).mapNotNull { it.customEmoji })
    }

    @Test fun mentionsRequireCompleteNamesOutsideLinksAddressesPathsAndCode() {
        val text = "(**@Alex.Smith**), @two_users-3. user@example.org /@path @abc@host @userя " +
            "`@literal` [@label](https://example.org) ![@alt](https://example.org/image) @" + "a".repeat(65)
        val tokens = spans(text)
        assertEquals(listOf("@Alex.Smith", "@two_users-3"), tokens.filter { it.mention }.map { it.text })
        assertEquals("https://example.org/", tokens.single { it.text == "@label" }.link)
    }

    @Test fun textFacesUseMattermostGlyphsInMessagesAndPreviews() {
        val text = ":D :-D :d :-d :) :-) ;) ;-) :O :-o :] :-] X-D :p :-P :[ :-@ :( :-( :'( :’-( :/ :-s :| :-$ :-x <3 </3"
        val expected = "😄 😄 😄 😄 🙂 🙂 😉 😉 😮 😱 😏 😏 😝 😛 😛 😡 😡 🙁 🙁 😢 😢 😕 😖 😐 😳 😷 ❤️ 💔"
        val tokens = spans(text)
        assertEquals(expected, tokens.joinToString("") { it.text })
        assertEquals(expected, readMarkdown(text).preview)
        assertTrue(tokens.none { it.customEmoji != null || it.link != null || it.mention })
    }

    @Test fun textFacesRespectWordBoundariesFormattingAndNamedEmoji() {
        val literal = "текст:D :Debug :D2 abc;-) exampleX-D C:/data 12:00"
        val text = "$literal **:D** :rocket: :D_team:\nПривет :D?"
        assertEquals("$literal 😄 🚀 :D_team: Привет 😄?", readMarkdown(text).preview)
        val tokens = spans(text)
        assertEquals("😄", tokens.single { it.bold }.text)
        assertEquals(listOf("D_team"), tokens.mapNotNull { it.customEmoji })
    }

    @Test fun textFacesStayLiteralInCodeAndLinks() {
        val url = "https://example.org/:D"
        val rows = spans("`:D ;-)` $url [See :D]($url) :D")
        assertEquals(MarkdownSpan(":D ;-)", code = true), rows.first())
        assertEquals(listOf(url, "See :D"), rows.filter { it.link == url }.map { it.text })
        assertEquals("😄", rows.last().text)
        assertEquals(MarkdownBlock.Source(":D <3"), readMarkdown("```\n:D <3\n```").blocks.single())
    }

    @Test fun invalidLinksRemoteImagesAndHtmlHaveNoActions() {
        val rows = spans("[ссылка](https://example.org/a) [интент](intent://unsafe) [код](javascript:foo) " +
            "[логин](https://user:pw@example.org) ![логотип](https://external.test/pic.png) <i>строка</i>")
        assertEquals(listOf("https://example.org/a"), rows.mapNotNull { it.link })
        assertEquals("логотип", rows.single { it.italic }.text)
    }

    @Test fun confirmationUsesTheWholeDisplayedLabelIncludingStyledRuns() {
        val destination = "https://other.example/login"
        for (label in listOf("https://sso.example/login", "sso.example", "sso.**example**",
            "https://other.example:8443", "https://other.example.test", "https://sso.example login")) {
            val tokens = spans("[$label]($destination)")
            assertTrue(label, tokens.isNotEmpty() && tokens.all { it.confirmLink && it.link == destination })
        }
        for (label in listOf("Документация", "OTHER.example", "https://other.example:443/help",
            "http://other.example", "Пример **текста**", "🔗", "v0.54.1", "0.55.0")) {
            assertTrue(label, spans("[$label]($destination)").none { it.confirmLink })
        }
        assertTrue(needsLinkConfirmation("https://example.org/", "http://example.org/login"))
        assertFalse(needsLinkConfirmation("https://bücher.example", "https://xn--bcher-kva.example/"))
    }

    @Test fun directionalControlsCannotReorderLinkedTextOrAuthors() {
        val label = "שלום 👩🏽‍💻"
        val raw = "\u202e$label\u202c"
        val message = "[$raw](https://example.org)"
        val tokens = spans(message)
        assertEquals(label, tokens.joinToString("") { it.text })
        assertTrue(tokens.all { it.confirmLink })
        val prefixed = spans("\u202e [label](https://other.example)")
        assertTrue(prefixed.single { it.link != null }.confirmLink)
        assertTrue(prefixed.none { it.text.any(Char::isBidiControl) })
        assertNull(safeUrl("https://example.org/\u2067file"))
        val post = ChatPost("post", "channel", "user", message, 0, authorOverride = raw)
        assertEquals(label, post.displayAuthor { "unused" })
        assertEquals(label, post.copy(authorOverride = "").displayAuthor { raw })
        assertEquals(raw, post.authorOverride)
        assertEquals(message, post.text)
    }

    @Test fun channelMentionsRespectBoundariesCodeAndExplicitLinkDestinations() {
        val rows = spans("(**~town-square**), ~backend_api. a~b /~user `~code` " +
            "[~label](https://example.org/~other) ~~старое~~ ~" + "a".repeat(65))
        assertEquals(listOf(ChatLink.Channel("town-square"), ChatLink.Channel("backend_api")),
            rows.mapNotNull { it.chatLink })
        assertTrue(rows.single { it.text == "~town-square" }.bold)
        assertEquals("https://example.org/~other", rows.single { it.text == "~label" }.link)
        assertTrue(rows.single { it.text == "старое" }.strike)
    }

    @Test fun linksUseParsedMattermostPathsInBareAutolinkAndMarkdownForms() {
        val id = "a".repeat(26)
        val rows = spans("($SERVER/alpha/pl/$id). <$SERVER/_redirect/pl/$id> " +
            "[пост](/pl/$id) [канал]($SERVER/team/channels/Town-Square/?x=1#anchor)")
        assertEquals(listOf(ChatLink.Post(id), ChatLink.Post(id), ChatLink.Post(id),
            ChatLink.Channel("town-square", "team")), rows.mapNotNull { it.chatLink })
        assertTrue(rows.none { it.link != null })
    }

    @Test fun linksToOtherOriginsAndUnsupportedPathsNeverBecomeInternalLookups() {
        val id = "b".repeat(26)
        val urls = listOf(
            "$SERVER.example.org/alpha/pl/$id", "$SERVER:8443/alpha/pl/$id",
            "https://example.org/?target=$SERVER/alpha/pl/$id", "$SERVER/alpha/pl/$id/extra",
            "$SERVER/alpha/pl/short", "$SERVER/alpha/channels/a%2Fb", "$SERVER/alpha/channels/other/extra",
        )
        val rows = spans(urls.joinToString(" ") + " [нет](//example.org/alpha/pl/$id)")
        assertTrue(rows.none { it.chatLink != null })
        assertEquals(urls, rows.mapNotNull { it.link })
    }

    @Test fun headingsNestedListsBlockquotesAndFences() {
        val blocks = readMarkdown("# Секция\n\n> Цитата\n\n3. Первый\n   - Подпункт\n4. Второй\n\n" +
            "```kt\nval x = \"**текст**\"\n```").blocks
        assertEquals(1, (blocks[0] as MarkdownBlock.Body).heading)
        assertTrue(blocks[1] is MarkdownBlock.Quote)
        val list = blocks[2] as MarkdownBlock.Items
        assertEquals(3, list.start)
        assertEquals(2, list.items.size)
        assertNull((list.items.first().last() as MarkdownBlock.Items).start)
        assertEquals(MarkdownBlock.Source("val x = \"**текст**\"", "kt"), blocks.last())
    }

    @Test fun tablePreservesAlignmentAndInlineMarkup() {
        val grid = readMarkdown("| A | B |\n|---|---:|\n|**x**|12|").blocks.single() as MarkdownBlock.Grid
        assertEquals(2, grid.rows.size)
        assertEquals(TableCell.Alignment.RIGHT, grid.rows[1][1].alignment)
        assertEquals(MarkdownSpan("x", bold = true), grid.rows[1][0].spans.single())
    }

    @Test fun cacheIsBoundedAndClearedBetweenAccounts() {
        val message = "**private**"
        val old = readMarkdown(message)
        assertSame(old, readMarkdown(message))
        repeat(193) { readMarkdown("test $it") }
        assertNull(cachedMarkdown(message))
        readMarkdown(message)
        clearMarkdownCache()
        assertNull(cachedMarkdown(message))
    }

    @Test fun excessiveNestingFallsBackToLiteralText() {
        val input = "> ".repeat(50) + "hello"
        assertEquals(input, spans(input).single().text)
    }
}

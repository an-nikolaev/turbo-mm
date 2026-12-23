package dev.mmalt

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PostPreviewLinksTest {
    private val self = "s".repeat(26)
    private val a = "a".repeat(26)
    private val b = "b".repeat(26)
    private val c = "c".repeat(26)
    private val d = "d".repeat(26)

    @After fun clear() = clearMarkdownCache()

    @Test fun scopedLinksInMarkdownBookmarksAndBotsUseTheServerPathOnce() {
        val original = SERVER
        val host = "https://example.invalid"
        val site = "$host/Org/chat"
        val text = "$site/team/pl/$a [absolute path](/Org/chat/_redirect/pl/$b) [short path](/pl/$c) $host/pl/$d"
        try {
            useServer(site)
            assertEquals(listOf(a, b, c), postPreviewIds(text, self))
            for (path in listOf("/team/channels/town-square", "/Org/chat/team/channels/town-square")) {
                assertEquals(ChatLink.Channel("town-square", "team"), siteLink(path)?.chatLink())
            }
            assertNull(siteLink("$host/Org/chat2/channels/other")?.chatLink())
            assertNull(siteLink("$host/team/pl/$a")?.chatLink())
            assertNull(siteLink("/../pl/$a"))
            assertNull(siteLink("//example.invalid/pl/$a"))
            assertEquals("$site/static/icon.png", webhookIconUrl("/Org/chat/static/icon.png"))
            assertEquals("$site/static/icon.png", webhookIconUrl("/static/icon.png"))
            useServer("$host/Org/chat2")
            assertNull(cachedMarkdown(text))
            assertEquals(listOf(c), postPreviewIds(text, self))
        } finally {
            useServer(original)
        }
    }

    @Test fun clickableDestinationsOnlyInDisplayOrderWithoutDuplicatesOrSelf() {
        val text = "$SERVER/pl/$self ($SERVER/example/pl/$a). " +
            "[**First** again](/_redirect/pl/$a) [Label](/pl/$b?from=chat#anchor) " +
            "<$SERVER/example/pl/$c/> $SERVER/pl/$d"
        assertEquals(listOf(a, b, c), postPreviewIds(text, self))
    }

    @Test fun quotedListsHeadingsAndTableLinksUseTheSameDestinationsAsMessages() {
        val text = "# [Title](/pl/$a)\n\n> - $SERVER/example/pl/$b\n\n---\n\n" +
            "| A | B |\n|---|---|\n| $SERVER/team/channels/example | [*Label*]($SERVER/pl/$c) |"
        assertEquals(listOf(a, b, c), postPreviewIds(text, self))
    }

    @Test fun codeFencesInlineCodeAndImageDestinationsDoNotLoadMessages() {
        val text = "`$SERVER/pl/$a` ![Preview]($SERVER/pl/$b)\n\n" +
            "```text\n[link](/pl/$c)\n```\n\n    $SERVER/pl/$d"
        assertTrue(postPreviewIds(text, self).isEmpty())
    }

    @Test fun otherSitesAndInvalidRoutesDoNotTriggerInternalLookups() {
        val text = "[$SERVER/pl/$a](https://example.org/) https://example.org/?next=$SERVER/pl/$a " +
            "$SERVER.example.org/pl/$b $SERVER:8443/pl/$c $SERVER/pl/short $SERVER/pl/$a/other " +
            "[$SERVER/pl/$a](//example.org/pl/$d) ~general [channel](/team/channels/example)"
        assertTrue(postPreviewIds(text, self).isEmpty())
    }

    @Test fun switchingOriginsReclassifiesTheSameMarkdownInBothDirections() {
        val original = SERVER
        val text = "$original/pl/$a [relative](/pl/$b) https://another.example.org/pl/$c"
        try {
            assertEquals(listOf(a, b), postPreviewIds(text, self))
            useServer("https://another.example.org")
            assertNull(cachedMarkdown(text))
            assertEquals(listOf(b, c), postPreviewIds(text, self))
        } finally {
            useServer(original)
        }
        assertEquals(listOf(a, b), postPreviewIds(text, self))
    }

    @Test fun escapedDestinationsSurviveTheFastPathAndExcessiveInputIsSkipped() {
        assertEquals(listOf(a, b), postPreviewIds("[first](/%70l/$a) [second](/pl&#47;$b)", self))
        val plain = "Ordinary text ".repeat(50)
        val large = "$SERVER/pl/$a " + "x".repeat(65_536)
        for (text in listOf(plain, large)) {
            assertFalse(mayContainPostPreview(text))
            assertTrue(postPreviewIds(text, self).isEmpty())
            assertNull(cachedMarkdown(text))
        }
        assertTrue(postPreviewIds("> ".repeat(50) + "$SERVER/pl/$a", self).isEmpty())
    }
}

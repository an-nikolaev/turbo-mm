package dev.mmalt

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class LanguageTest {
    @Test fun systemUsesDeviceLanguageAndExplicitChoiceWins() {
        assertSame(UiStrings.Russian, AppLanguage.System.resolve(Locale.forLanguageTag("ru-RU")))
        assertSame(UiStrings.English, AppLanguage.System.resolve(Locale.UK))
        assertSame(UiStrings.English, AppLanguage.English.resolve(Locale.forLanguageTag("ru")))
        assertSame(UiStrings.Russian, AppLanguage.Russian.resolve(Locale.US))
    }

    @Test fun onlySystemCategoriesAndGeneratedLabelsChangeLanguage() {
        val a = ChatChannel("a", ChannelKind.Public, "Себе", 1, teamId = "team")
        val b = a.copy(id = "b", title = "Избранное")
        val directory = Directory(listOf(a, b))
        val folders = SidebarState(listOf(
            SidebarFolder("fav", "team", "favorites", "Избранное", "", false, listOf("a")),
            SidebarFolder("other", "team", "custom", "Избранное", "", false, listOf("b")),
        ))
        val ui = UiStrings.English
        assertEquals(listOf("Favorites", "Избранное"), sidebarSections(directory, folders, ui = ui).map { it.title })
        assertEquals("fav", sidebarSections(directory, folders, "favorites", ui).single().id)
        assertEquals("Себе", a.displayTitle(ui))
        val self = a.copy(generatedTitle = GeneratedTitle.Self)
        assertEquals("You", self.displayTitle(ui))
        assertEquals("Вы", self.displayTitle(UiStrings.Russian))
        val original = "Вложение\nВложения · 1"
        val post = JSONObject().put("message", original).put("create_at", 2).toPost("p".repeat(26), "a")
        assertEquals(original, post.displayText(ui))
        val page = ThreadPage(listOf(ThreadEntry(post.copy(otherFiles = 1))))
        assertEquals(original + "\nAttachments · 1",
            parseCachedThread(page.serialize(), setOf("a"), post.id).rows.first().post.displayText(ui))
    }

    @Test fun emojiEventsOnlyInvalidateTheEmojiCatalog() {
        for (event in listOf("emoji_added", "emoji_deleted")) {
            assertEquals(LiveEvent.Change(null, emojis = true), liveEvent("""{"event":"$event"}"""))
        }
    }
}

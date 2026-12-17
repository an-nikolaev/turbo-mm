package dev.mmalt

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BotCardSnapshotTest {
    private val channel = "c".repeat(26)
    private val root = "r".repeat(26)
    private val self = "a".repeat(26)
    private val post = ChatPost(root, channel, self, "build", 7, authorOverride = "Robot",
        cardsJson = """[{"title":"Result","fields":[{"title":"Queue","value":"almost empty"}],"footer":"Finished"}]""",
        webhook = true, iconUrl = "https://chat.example.org/icon.png")

    @Test fun cardAndWebhookSurviveThreadAndReactionSnapshots() {
        val page = ThreadPage(listOf(ThreadEntry(post)))
        assertEquals(page, parseCachedThread(page.serialize(), setOf(channel), root))
        val key = "smile:" + "u".repeat(26)
        val item = ReceivedReaction(post.copy(reactions = listOf(key)), key, 17, true, 18)
        val feed = ReactionFeedState(listOf(item), fetchedAt = 21)
        assertEquals(feed, decodeFeed(feed.encodeFeed(self), self, setOf(channel)))
        val old = JSONObject(page.serialize())
        val row = old.getJSONArray("posts").getJSONObject(0)
        row.remove("cards")
        row.remove("webhook")
        row.remove("icon")
        val restored = parseCachedThread(old.toString(), setOf(channel), root).rows.single().post
        assertEquals(post.copy(cardsJson = null, webhook = false, iconUrl = null), restored)
    }

    @Test fun hiddenPostAndUntrustedAvatarNeverRestorePrivateContent() {
        for (hidden in listOf(post.copy(deleted = true), post.copy(caption = PostCaption.Disappearing))) {
            val data = ThreadPage(listOf(ThreadEntry(hidden))).serialize()
            assertFalse(data.contains("Result"))
            assertFalse(data.contains("icon.png"))
            val restored = parseCachedThread(data, setOf(channel), root).rows.single().post
            assertFalse(restored.webhook)
            assertNull(restored.iconUrl)
            assertNull(restored.cardsJson)
            assertEquals(hidden.deleted, restored.deleted)
            assertEquals(hidden.caption, restored.caption)
        }
        val page = ThreadPage(listOf(ThreadEntry(post.copy(iconUrl = "file:///private"))))
        val restored = parseCachedThread(page.serialize(), setOf(channel), root).rows.single().post
        assertNull(restored.iconUrl)
        assertEquals(post.cardsJson, restored.cardsJson)
    }

    @Test fun offlineSearchMatchesFieldAndCaptionTogetherButIgnoresHiddenAndNonContentData() {
        val room = ChatChannel(channel, ChannelKind.Public, "Builds", 14, slug = "builds")
        val directory = Directory(listOf(room), self, 19)
        fun query(text: String) = LocalQuery(text, directory)
        val filter = query("""in:builds from:robot build queue "almost empty" FINISHED""")
        assertTrue(filter.matches(post, null))
        assertFalse(filter.matches(post.copy(deleted = true), null))
        assertFalse(filter.matches(post.copy(caption = PostCaption.Disappearing), null))
        assertFalse(filter.matches(post.copy(cardsJson = "{broken"), null))
        assertFalse(query("icon.png").matches(post, null))
        assertFalse(query("from:someone result").matches(post, null))
        assertFalse(query("in:other result").matches(post, null))
    }
}

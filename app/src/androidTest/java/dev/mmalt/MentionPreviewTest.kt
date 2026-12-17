package dev.mmalt

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MentionPreviewTest {
    @Test fun directMentionsUseOnlyTheCurrentAccountsRecentAccessibleWindows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val cache = RoomChatCache(db)
            val preview = RoomMentionPreview(db)
            val rooms = List(17) { ChatChannel("room$it", ChannelKind.Public, "Room $it", it.toLong()) }
            val directory = Directory(rooms, "me")
            val rules = MentionKeys(JSONObject("""{"id":"me","username":"alex","notify_props":{"mention_keys":"urgent"}}"""), "me")
            cache.replaceDirectory(directory)
            for ((i, room) in rooms.dropLast(1).withIndex()) {
                val text = if (i == 0 || i == 15) "@alex" else "Hello"
                val post = ChatPost("post$i", room.id, "author", text, i.toLong())
                cache.savePage(room.id, PostPage(listOf(post), null), null, i.toLong() + 1)
            }
            val room = rooms.last().id
            fun post(i: Int, text: String) = ChatPost("last$i", room, "author", text, 500L - i)
            val page = List(101) { i ->
                when (i) {
                    0 -> post(i, "urgent **@Alex**")
                    1 -> post(i, "urgent `@alex`")
                    2 -> post(i, "@alex.smith")
                    3 -> post(i, "@alex").copy(system = true)
                    4 -> post(i, "@alex").copy(deleted = true)
                    5 -> post(i, "@alex").copy(reply = true, rootId = "last4")
                    99, 100 -> post(i, "@alex")
                    else -> post(i, "Hello")
                }
            }
            cache.savePage(room, PostPage(page, null), null, 17)
            val hits = preview.load(directory, rules)
            assertEquals(listOf("last0", "last99", "post15"), hits.map { it.post.id })
            assertEquals("@Alex", hits.first().key)
            val reduced = directory.copy(channels = listOf(rooms[15]))
            assertEquals("post15", preview.load(reduced, rules).single().post.id)
            assertTrue(preview.load(directory.copy(selfId = "someoneElse"), rules).isEmpty())
        } finally {
            db.close()
        }
    }
}

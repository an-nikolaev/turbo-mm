package dev.mmalt

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BotCardCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "bot-cards-${UUID.randomUUID()}.db"
    private lateinit var db: ChatDatabase
    private val cache get() = RoomChatCache(db)
    private val channel = "c".repeat(26)
    private val root = "r".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Alerts", 5, slug = "alerts")), "me", 10)
    private val oldPost = ChatPost(root, channel, "sender", "", 17, caption = PostCaption.Attachment)
    private val position = ReadPosition(channel, root, 17, 11, 1)
    private val updated = oldPost.copy(text = "release", caption = null, authorOverride = "Reporter",
        webhook = true, iconUrl = "https://chat.example.org/icon.png",
        cardsJson = """[{"title":"Monitor","text":"sample alert"}]""")

    @Before fun open() {
        // Frozen ChatDatabase_Impl schema v9 from version 0.13.0, including the old placeholder.
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            old.execSQL("CREATE TABLE directory (selfId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, slot INTEGER NOT NULL, username TEXT NOT NULL, PRIMARY KEY(slot))")
            old.execSQL("CREATE TABLE channels (id TEXT NOT NULL, kind TEXT NOT NULL, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, peerId TEXT, teamName TEXT NOT NULL, teamId TEXT NOT NULL, totalCount INTEGER NOT NULL, totalRootCount INTEGER NOT NULL, teamSlug TEXT NOT NULL, slug TEXT NOT NULL, generatedTitle TEXT, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE profiles (id TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE timelines (channelId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, cursor TEXT, PRIMARY KEY(channelId), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
            old.execSQL("CREATE TABLE posts (ordinal INTEGER NOT NULL, id TEXT NOT NULL, channelId TEXT NOT NULL, userId TEXT NOT NULL, text TEXT NOT NULL, createdAt INTEGER NOT NULL, edited INTEGER NOT NULL, reply INTEGER NOT NULL, deleted INTEGER NOT NULL, system INTEGER NOT NULL, authorOverride TEXT NOT NULL, rootId TEXT NOT NULL, replyCount INTEGER NOT NULL, imageIds TEXT NOT NULL, reactions TEXT NOT NULL, following INTEGER, caption TEXT, otherFiles INTEGER NOT NULL, files TEXT NOT NULL, participantIds TEXT NOT NULL, participantCount INTEGER NOT NULL, linkPreview TEXT, PRIMARY KEY(channelId, id), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
            old.execSQL("CREATE INDEX index_posts_channelId_ordinal ON posts (channelId, ordinal)")
            old.execSQL("CREATE TABLE extras (cacheKey TEXT NOT NULL, part INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY(cacheKey, part))")
            old.execSQL("CREATE TABLE read_positions (channelId TEXT NOT NULL, postId TEXT NOT NULL, readAt INTEGER NOT NULL, serverAt INTEGER NOT NULL, seen INTEGER NOT NULL, PRIMARY KEY(channelId), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
            old.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            old.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'cdbcde8612ead9dda44dd25b2cee3f4b')")
            old.execSQL("INSERT INTO directory VALUES ('me', 10, 0, '')")
            old.execSQL("INSERT INTO channels VALUES ('$channel', 'Public', 'Alerts', 5, NULL, '', '', 0, 0, '', 'alerts', NULL)")
            old.execSQL("INSERT INTO timelines VALUES ('$channel', 25, '$root')")
            old.execSQL("INSERT INTO posts VALUES (0, '$root', '$channel', 'sender', '', 17, 0, 0, 0, 0, '', '', 0, '', '', NULL, 'Attachment', 0, '', '', 0, NULL)")
            old.execSQL("INSERT INTO extras VALUES ('thread:$channel:draft:', 0, X'6869')")
            old.execSQL("INSERT INTO read_positions VALUES ('$channel', '$root', 17, 11, 1)")
            old.version = 9
        }
        db = ChatDatabase.open(context, name)
    }

    @After fun cleanup() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
    }

    @Test fun oldMessagesAndDraftsRemainAndRefreshAddsSearchableCards() = runBlocking {
        assertEquals(directory, cache.directory())
        assertEquals(Timeline(listOf(oldPost), 25, root), cache.timeline(channel))
        assertEquals(listOf(position), cache.positions())
        assertEquals("hi", cache.read("thread:$channel:draft:"))
        cache.savePage(channel, PostPage(listOf(updated), null), null, 35)
        val reply = updated.copy(id = "p".repeat(26), rootId = root, reply = true, createdAt = 27,
            text = "", cardsJson = """[{"text":"answer details"}]""")
        val thread = ThreadPage(listOf(ThreadEntry(updated), ThreadEntry(reply)))
        cache.write("thread:$channel:$root", thread.serialize())
        db.close()
        db = ChatDatabase.open(context, name)
        assertEquals(updated, cache.cachedPost(root))
        assertEquals(listOf(position), cache.positions())
        assertEquals(listOf(updated), cache.searchLocal("release MONITOR in:alerts", directory).posts)
        assertEquals(listOf(reply), cache.searchLocal("details in:alerts", directory).posts)
        assertTrue(cache.searchLocal("icon.png", directory).posts.isEmpty())
        assertTrue(cache.searchLocal("monitor in:elsewhere", directory).posts.isEmpty())
        cache.removeChannel(channel)
        assertTrue(cache.searchLocal("details", directory).posts.isEmpty())
        assertNull(cache.cachedPost(root))
    }

    @Test fun tombstonesAndDisappearingMessagesDropCachedCardsAndWebhookIdentity() = runBlocking {
        val hidden = updated.copy(id = "hidden", caption = PostCaption.Disappearing)
        val removed = updated.copy(id = "removed", deleted = true)
        cache.savePage(channel, PostPage(listOf(updated, hidden, removed), null), null, 35)
        cache.clearPost(channel, root)
        assertTrue(cache.searchLocal("monitor", directory).posts.isEmpty())
        db.openHelper.readableDatabase.query("SELECT text, cardsJson, webhook, iconUrl FROM posts").use { rows ->
            assertEquals(3, rows.count)
            while (rows.moveToNext()) {
                assertEquals("", rows.getString(0))
                assertTrue(rows.isNull(1))
                assertEquals(0, rows.getInt(2))
                assertTrue(rows.isNull(3))
            }
        }
    }

    @Test fun offlineResultsPreferCardsOverOldPlaceholdersAndNeverReviveHiddenPosts() = runBlocking {
        val key = "thread:$channel:$root"
        val answer = updated.copy(id = "a".repeat(26), rootId = root, reply = true, createdAt = 19)
        val snapshot = ThreadPage(listOf(ThreadEntry(updated), ThreadEntry(answer)))
        cache.write(key, snapshot.serialize())
        // A filter-only query also matches the v9 placeholder in the channel.
        assertEquals(listOf(answer, updated), cache.searchLocal("in:alerts", directory).posts)
        for (hidden in listOf(updated.copy(deleted = true), updated.copy(caption = PostCaption.Disappearing))) {
            cache.savePage(channel, PostPage(listOf(hidden), null), null, 35)
            assertTrue(cache.searchLocal("monitor", directory).posts.isEmpty())
        }
        cache.savePage(channel, PostPage(listOf(updated), null), null, 36)
        cache.write(key, ThreadPage(listOf(ThreadEntry(oldPost))).serialize())
        assertEquals(listOf(updated), cache.searchLocal("in:alerts", directory).posts)
    }
}

package dev.mmalt

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FeatureCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "features-${UUID.randomUUID()}.db"
    private lateinit var db: ChatDatabase
    private val cache get() = RoomChatCache(db)
    private val chat = ChatChannel("dm", ChannelKind.Direct, "Personal", 10, "peer", "Team")
    private val directory = Directory(listOf(chat), "me", 40, mapOf("peer" to "Person"))
    private val post = ChatPost("first", "dm", "peer", "Saved", 9, edited = true)

    @Before fun upgrade() {
        // Frozen ChatDatabase_Impl v1 schema shipped with 0.2.0. Test the real file upgrade.
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            old.execSQL("CREATE TABLE directory (selfId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, slot INTEGER NOT NULL, PRIMARY KEY(slot))")
            old.execSQL("CREATE TABLE channels (id TEXT NOT NULL, kind TEXT NOT NULL, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, peerId TEXT, teamName TEXT NOT NULL, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE profiles (id TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE timelines (channelId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, cursor TEXT, PRIMARY KEY(channelId), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE TABLE posts (ordinal INTEGER NOT NULL, id TEXT NOT NULL, channelId TEXT NOT NULL, userId TEXT NOT NULL, text TEXT NOT NULL, createdAt INTEGER NOT NULL, edited INTEGER NOT NULL, reply INTEGER NOT NULL, deleted INTEGER NOT NULL, system INTEGER NOT NULL, authorOverride TEXT NOT NULL, PRIMARY KEY(channelId, id), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_posts_channelId_ordinal ON posts (channelId, ordinal)")
            old.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            old.execSQL("INSERT INTO room_master_table VALUES (42, '402de0db288060596509bc87c2e72468')")
            old.execSQL("INSERT INTO directory VALUES ('me', 40, 0)")
            old.execSQL("INSERT INTO channels VALUES ('dm', 'Direct', 'Personal', 10, 'peer', 'Team')")
            old.execSQL("INSERT INTO profiles VALUES ('peer', 'Person')")
            old.execSQL("INSERT INTO timelines VALUES ('dm', 30, 'first')")
            old.execSQL("INSERT INTO posts VALUES (0, 'first', 'dm', 'peer', 'Saved', 9, 1, 0, 0, 0, '')")
            old.version = 1
        }
        db = ChatDatabase.open(context, name)
    }

    @After fun cleanup() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
    }

    @Test fun oldRowsAndCursorSurviveThenNewFieldsPersistAfterReopening() = runBlocking {
        assertEquals(directory, cache.directory())
        assertEquals(Timeline(listOf(post), 30, "first", directory.names), cache.timeline("dm"))
        val changed = directory.copy(username = "tester", channels = listOf(
            chat.copy(teamId = "team", teamSlug = "alpha", slug = "chat", totalCount = 12, totalRootCount = 7),
        ))
        cache.replaceDirectory(changed)
        val reply = post.copy(id = "reply", reply = true, rootId = "first", imageIds = listOf("a".repeat(26), "b".repeat(26)))
        val page = listOf(reply, post.copy(replyCount = 1))
        cache.savePage("dm", PostPage(page, "first"), null, 60)
        val position = ReadPosition("dm", post.id, post.createdAt, 3, 1)
        cache.savePosition(position)
        db.close()
        db = ChatDatabase.open(context, name)
        assertEquals(changed, cache.directory())
        assertEquals(Timeline(page, 60, "first", directory.names), cache.timeline("dm"))
        assertEquals(listOf(position), cache.positions())
        assertEquals(post.copy(replyCount = 1), cache.cachedPost(post.id))
        cache.removeChannel("dm")
        assertTrue(cache.positions().isEmpty())
        assertNull(cache.cachedPost(post.id))
    }

    @Test fun utf8CodePointsCanCrossChunkBoundariesAndShorterWritesLeaveNoTail() = runBlocking {
        val key = "thread:dm:first"
        val large = "x" + "🚀".repeat(580_000)
        cache.write(key, large)
        assertTrue(db.chatDao().parts(key).size > 1)
        assertTrue(large == cache.read(key))
        cache.write(key, "коротко")
        assertEquals("коротко", cache.read(key))
        cache.write(key, "")
        assertEquals("", cache.read(key))
        cache.remove(key)
        assertNull(cache.read(key))
    }

    @Test fun outboxMoveAndLocalSearchSurviveDatabaseUpgradeAndRestart() = runBlocking {
        val channel = chat.copy(id = "a".repeat(26), slug = "chat")
        val owner = directory.copy(channels = listOf(channel))
        cache.replaceDirectory(owner)
        val target = MessageTarget(channel.id, "b".repeat(26))
        val item = Outgoing("local-test", target, "not sent", listOf(Attachment("f".repeat(26), "info.txt")), 100)
        cache.write(target.key, """{"text":"not sent"}""")
        cache.storeOutgoing(item, moveDraft = true)
        val match = post.copy(channelId = channel.id, linkPreview = "preview")
        cache.savePage(channel.id, PostPage(listOf(match), null), null, 60)
        db.close()
        db = ChatDatabase.open(context, name)
        assertNull(cache.read(target.key))
        assertEquals(listOf(item), cache.queued())
        assertEquals(listOf(match), cache.searchLocal("in:chat saved", owner).posts)
        assertTrue(cache.searchLocal("not sent", owner).posts.isEmpty())
        cache.storeOutgoing(item.copy(delivery = Delivery.Sending), moveDraft = false)
        assertEquals(Delivery.Unconfirmed, cache.queued().single().delivery)
        cache.removeChannel(channel.id)
        assertTrue(cache.queued().isEmpty())
        assertTrue(cache.searchLocal("saved", owner).posts.isEmpty())
    }

    @Test fun oversizedDraftFailsWithoutErasingLastSavedText() = runBlocking {
        val key = MessageTarget(chat.id).key
        cache.write(key, "previous")
        val rejected = runCatching { cache.write(key, "я".repeat(2 * 1024 * 1024 + 1)) }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertEquals("previous", cache.read(key))
    }

    @Test fun draftIndexReadsMultipartAndLegacyDraftsButNeverOtherThreadCaches() = runBlocking {
        val channel = MessageTarget(chat.id)
        val thread = MessageTarget(chat.id, post.id)
        cache.write("thread:dm:first", "cached posts")
        cache.write("thread:list:dm", "recent threads")
        cache.write(channel.key, """{"text":"legacy"}""")
        cache.write(thread.key, """{"text":"${"я".repeat(200_000)}"}""")
        db.close()
        db = ChatDatabase.open(context, name)
        assertEquals(listOf(channel.key, thread.key), cache.draftKeys())
        val index = cache.readDraftIndex(setOf(chat.id))
        assertEquals("legacy", index.items.getValue(channel).text)
        assertEquals("я".repeat(500), index.items.getValue(thread).text)
        cache.removeChannel(chat.id)
        assertTrue(cache.draftKeys().isEmpty())
    }

    @Test fun deniedChannelLosesAllItsThreadsAndTheListAndRejectsLateWrites() = runBlocking {
        val other = ChatChannel("other", ChannelKind.Public, "Public", 5)
        cache.replaceDirectory(directory.copy(channels = listOf(chat, other)))
        cache.write("thread:dm:first", "private")
        cache.write("thread:dm:another", "second")
        cache.write("thread:list:team", "private summary")
        cache.write("thread:other:topic", "public")
        cache.removeChannel("dm")
        cache.write("thread:dm:first", "late")
        assertNull(cache.read("thread:dm:first"))
        assertNull(cache.read("thread:dm:another"))
        assertNull(cache.read("thread:list:team"))
        assertEquals("public", cache.read("thread:other:topic"))
        cache.write("thread:list:team", "public summary")
        cache.replaceDirectory(directory)
        assertNull(cache.read("thread:other:topic"))
        assertNull(cache.read("thread:list:team"))
    }

    @Test fun newAccountWithTheSameChannelIdsStartsWithoutOldContent() = runBlocking {
        cache.write("thread:dm:first", "private")
        cache.write("thread:list:team", "private summary")
        cache.write("folders", "private folder")
        cache.replaceDirectory(directory.copy(selfId = "another", names = emptyMap()))
        assertNull(cache.read("thread:dm:first"))
        assertNull(cache.read("thread:list:team"))
        assertNull(cache.read("folders"))
        assertTrue(cache.directory().names.isEmpty())
        assertEquals(Timeline(), cache.timeline("dm"))
    }

    @Test fun selfNameWithoutPeerSurvivesReopenAndIsClearedOnAccountSwitch() = runBlocking {
        val self = chat.copy(id = "self", peerId = null, generatedTitle = GeneratedTitle.Self)
        val next = directory.copy(channels = listOf(self, chat), names = directory.names + ("me" to "Alex Smith"))
        cache.replaceDirectory(next)
        db.close()
        db = ChatDatabase.open(context, name)
        val restored = cache.directory()
        assertEquals("Alex Smith (вы)", self.label(restored, UiStrings.Russian))
        assertEquals("Person", chat.label(restored, UiStrings.Russian))
        cache.replaceDirectory(next.copy(selfId = "other", names = emptyMap(), username = "other"))
        assertEquals("@other (you)", self.label(cache.directory(), UiStrings.English))
    }
}

package dev.mmalt

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ChatDatabaseTest {
    private lateinit var db: ChatDatabase
    private lateinit var cache: ChatCache
    private val room = ChatChannel("room", ChannelKind.Public, "Room", 10, teamName = "Unit")
    private val direct = ChatChannel("dm", ChannelKind.Direct, "Direct", 20, peerId = "peer")
    private val directory = Directory(listOf(direct, room), "me", 40)

    @Before fun open() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        cache = RoomChatCache(db)
    }

    @After fun close() = db.close()

    private fun post(id: String) = ChatPost(id, room.id, "author", "Synthetic $id", createdAt = 100)

    @Test fun targetedActivityOnlyChangesExistingRowsForTheCurrentAccount() = runBlocking {
        val local = cache as RoomChatCache
        local.replaceDirectory(directory)
        local.savePage(room.id, PostPage(listOf(post("one")), null), null, 55)
        val changed = room.copy(updatedAt = 61, totalCount = 13)
        assertEquals(false, local.saveActivity("other", listOf(changed)))
        assertEquals(false, local.saveActivity("me", listOf(changed, changed.copy(id = "unknown"))))
        assertEquals(directory, local.directory())
        assertEquals(true, local.saveActivity("me", listOf(changed)))
        assertEquals(directory.copy(channels = listOf(changed, direct)), local.directory())
        assertEquals(listOf(post("one")), local.timeline(room.id).posts)
        local.removeChannel(room.id)
        assertEquals(false, local.saveActivity("me", listOf(changed)))
        assertEquals(listOf(direct), local.directory().channels)
    }

    private suspend fun latest(vararg ids: String, more: Boolean = true, time: Long = 50) {
        val page = PostPage(ids.map(::post), if (more) ids.last() else null)
        cache.savePage(room.id, page, null, time)
    }

    @Test fun fileEditsPreserveTimelineOrderAndDoNotRecreateRemovedPosts() = runBlocking {
        cache.replaceDirectory(directory)
        latest("new", "old")
        val updated = post("old").copy(text = "", imageIds = listOf("p".repeat(26), "a".repeat(26), "z".repeat(26)),
            files = listOf(Attachment("f".repeat(26), "test.txt")), otherFiles = 1)
        val local = cache as RoomChatCache
        local.updateAttachments(updated)
        assertEquals(listOf(post("new"), updated.copy(edited = true)), local.timeline(room.id).posts)
        local.clearPost(room.id, "old")
        local.updateAttachments(updated)
        assertEquals(listOf(post("new")), local.timeline(room.id).posts)
    }

    @Test fun confirmedAlbumOrderSurvivesReopeningAndFollowsPostMembershipAndAccount() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "sent-albums-${UUID.randomUUID()}.db"
        suspend fun withStore(check: suspend RoomChatCache.() -> Unit) {
            val disk = ChatDatabase.open(context, name)
            try { RoomChatCache(disk).check() } finally { disk.close() }
        }
        val channel = room.copy(id = "c".repeat(26))
        val other = room.copy(id = "d".repeat(26))
        val owner = "u".repeat(26)
        val rooms = Directory(listOf(channel, other), owner, 40)
        val ids = listOf("z", "a", "f").map { it.repeat(26) }
        val album = SentAlbum(channel.id, owner, ids)
        val sent = ChatPost("p".repeat(26), channel.id, owner, "", 100, imageIds = listOf(ids[1], ids[0], ids[2]))
        val item = Outgoing("i".repeat(26), MessageTarget(channel.id), "",
            ids.map { Attachment(it, "$it.jpg") }, 90, Delivery.Unconfirmed)
        val replyId = "r".repeat(26)
        val otherId = "s".repeat(26)
        val reply = SentAlbum(channel.id, owner, listOf("m".repeat(26), "l".repeat(26)))
        val retained = SentAlbum(other.id, owner, listOf("x".repeat(26), "w".repeat(26)))
        try {
            withStore {
                replaceDirectory(rooms)
                storeOutgoing(item, moveDraft = false)
                discard(item)
                assertEquals(emptyList<Outgoing>(), queued())
                assertEquals(emptyMap<String, SentAlbum>(), sentAlbums.value)
                storeOutgoing(item, moveDraft = false)
                savePage(channel.id, PostPage(listOf(sent), null), null, 110)
                assertEquals(listOf(item), queued())
                delivered(item, sent.id, owner)
                assertEquals(mapOf(sent.id to album), sentAlbums.value)
            }
            withStore {
                assertEquals(emptyList<Outgoing>(), queued())
                assertEquals(mapOf(sent.id to album), sentAlbums.value)
                val restored = timeline(channel.id).posts.single()
                assertEquals(sent, restored)
                assertEquals(ids, restored.orderedImages(sentAlbums.value))
                setSentAlbum(replyId, reply)
                setSentAlbum(otherId, retained)
                clearPost(channel.id, sent.id)
                assertEquals(mapOf(replyId to reply, otherId to retained), sentAlbums.value)
                val removed = sent.copy(id = "t".repeat(26), deleted = true)
                setSentAlbum(removed.id, album)
                savePage(channel.id, PostPage(listOf(removed), null), null, 120)
                assertEquals(mapOf(replyId to reply, otherId to retained), sentAlbums.value)
            }
            withStore {
                directory()
                assertEquals(mapOf(replyId to reply, otherId to retained), sentAlbums.value)
                removeChannel(channel.id)
                assertEquals(mapOf(otherId to retained), sentAlbums.value)
                replaceDirectory(rooms)
            }
            withStore {
                directory()
                assertEquals(mapOf(otherId to retained), sentAlbums.value)
                replaceDirectory(rooms.copy(selfId = "v".repeat(26)))
                assertEquals(emptyMap<String, SentAlbum>(), sentAlbums.value)
                replaceDirectory(rooms)
            }
            withStore {
                directory()
                assertEquals(emptyMap<String, SentAlbum>(), sentAlbums.value)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun v10KeepsPostsDraftsAndProgressThenRefreshPersistsMembershipAcrossReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "membership-${UUID.randomUUID()}.db"
        val legacy = post("old").copy(system = true)
        val refreshed = legacy.copy(membership = true)
        val notice = post("header").copy(system = true)
        val position = ReadPosition(room.id, legacy.id, 100, 90, 1)
        try {
            // Frozen schema from the v10 ChatDatabase_Impl, before post types could be distinguished.
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("CREATE TABLE directory (selfId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, slot INTEGER NOT NULL, username TEXT NOT NULL, PRIMARY KEY(slot))")
                old.execSQL("CREATE TABLE channels (id TEXT NOT NULL, kind TEXT NOT NULL, title TEXT NOT NULL, updatedAt INTEGER NOT NULL, peerId TEXT, teamName TEXT NOT NULL, teamId TEXT NOT NULL, totalCount INTEGER NOT NULL, totalRootCount INTEGER NOT NULL, teamSlug TEXT NOT NULL, slug TEXT NOT NULL, generatedTitle TEXT, PRIMARY KEY(id))")
                old.execSQL("CREATE TABLE profiles (id TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(id))")
                old.execSQL("CREATE TABLE timelines (channelId TEXT NOT NULL, fetchedAt INTEGER NOT NULL, cursor TEXT, PRIMARY KEY(channelId), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
                old.execSQL("CREATE TABLE posts (ordinal INTEGER NOT NULL, id TEXT NOT NULL, channelId TEXT NOT NULL, userId TEXT NOT NULL, text TEXT NOT NULL, createdAt INTEGER NOT NULL, edited INTEGER NOT NULL, reply INTEGER NOT NULL, deleted INTEGER NOT NULL, system INTEGER NOT NULL, authorOverride TEXT NOT NULL, rootId TEXT NOT NULL, replyCount INTEGER NOT NULL, imageIds TEXT NOT NULL, reactions TEXT NOT NULL, following INTEGER, caption TEXT, otherFiles INTEGER NOT NULL, files TEXT NOT NULL, participantIds TEXT NOT NULL, participantCount INTEGER NOT NULL, linkPreview TEXT, cardsJson TEXT, webhook INTEGER NOT NULL DEFAULT 0, iconUrl TEXT, PRIMARY KEY(channelId, id), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
                old.execSQL("CREATE INDEX index_posts_channelId_ordinal ON posts (channelId, ordinal)")
                old.execSQL("CREATE TABLE extras (cacheKey TEXT NOT NULL, part INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY(cacheKey, part))")
                old.execSQL("CREATE TABLE read_positions (channelId TEXT NOT NULL, postId TEXT NOT NULL, readAt INTEGER NOT NULL, serverAt INTEGER NOT NULL, seen INTEGER NOT NULL, PRIMARY KEY(channelId), FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE )")
                old.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                old.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '9ddf237b2246c35706cdf9a9a5ade451')")
                old.execSQL("INSERT INTO directory VALUES ('me', 40, 0, '')")
                old.execSQL("INSERT INTO channels VALUES ('room', 'Public', 'Room', 10, NULL, 'Unit', '', 0, 0, '', '', NULL)")
                old.execSQL("INSERT INTO timelines VALUES ('room', 50, 'old')")
                old.execSQL("INSERT INTO posts VALUES (0, 'old', 'room', 'author', 'Synthetic old', 100, 0, 0, 0, 1, '', '', 0, '', '', NULL, NULL, 0, '', '', 0, NULL, NULL, 0, NULL)")
                old.execSQL("INSERT INTO extras VALUES ('thread:room:draft:', 0, X'6869')")
                old.execSQL("INSERT INTO read_positions VALUES ('room', 'old', 100, 90, 1)")
                old.version = 10
            }
            val migrated = ChatDatabase.open(context, name)
            try {
                val store = RoomChatCache(migrated)
                assertEquals(directory.copy(channels = listOf(room)), store.directory())
                assertEquals(Timeline(listOf(legacy), 50, "old"), store.timeline(room.id))
                assertEquals(listOf(position), store.positions())
                assertEquals("hi", store.read("thread:room:draft:"))
                store.savePage(room.id, PostPage(listOf(notice, refreshed), "old"), null, 60)
            } finally {
                migrated.close()
            }
            val reopened = ChatDatabase.open(context, name)
            try {
                val store = RoomChatCache(reopened)
                assertEquals(Timeline(listOf(notice, refreshed), 60, "old"), store.timeline(room.id))
                assertEquals(refreshed, store.cachedPost("old"))
                assertEquals(listOf(position), store.positions())
                assertEquals("hi", store.read("thread:room:draft:"))
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun orderingAndProfileResolutionAreScopedToTheSelectedData() = runBlocking {
        assertEquals(Directory(), cache.directory())
        cache.replaceDirectory(directory.copy(channels = listOf(room, direct)))
        latest("b", "z", "a")
        cache.saveNames(mapOf("peer" to "Peer", "author" to "Author", "other" to "Other"))
        assertEquals(directory.copy(names = mapOf("peer" to "Peer")), cache.directory())
        val expected = Timeline(listOf(post("b"), post("z"), post("a")), 50, "a", mapOf("author" to "Author"))
        assertEquals(expected, cache.timeline(room.id))
        assertEquals(Timeline(), cache.timeline(direct.id))
        cache.replaceDirectory(directory.copy(channels = listOf(room.copy(title = "Renamed"))))
        assertEquals(expected, cache.timeline(room.id))
    }

    @Test fun warmingDoesNotDecodeOrTruncateOversizedHistories() = runBlocking {
        cache.replaceDirectory(directory)
        latest(*Array(301) { "item-$it" })
        assertEquals(null, cache.smallTimeline(room.id, 300))
        assertEquals(301, cache.smallTimeline(room.id, 301)?.posts?.size)
        assertEquals(301, cache.timeline(room.id).posts.size)
        assertEquals(Timeline(), cache.smallTimeline(direct.id, 300))
    }

    @Test fun refreshingAnOverlappingPageReconcilesEditsAndDeletesButKeepsOlderHistory() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p6", "p5", "p4", "p3")
        cache.savePage(room.id, PostPage(listOf(post("p2"), post("p1")), "p1"), "p3", 60)
        assertEquals(50L, cache.timeline(room.id).fetchedAt)
        val edited = post("p6").copy(text = "Updated", edited = true, reply = true)
        val refreshed = PostPage(listOf(post("p7"), edited, post("p4").copy(deleted = true)), "p4")
        cache.savePage(room.id, refreshed, null, 70)
        val expected = Timeline(listOf(post("p7"), edited, post("p3"), post("p2"), post("p1")), 70, "p1")
        assertEquals(expected, cache.timeline(room.id))
        cache.savePage(room.id, PostPage(emptyList(), null), "p1", 80)
        assertEquals(expected.copy(before = null), cache.timeline(room.id))
        cache.savePage(room.id, refreshed, null, 90)
        assertEquals(expected.copy(fetchedAt = 90, before = null), cache.timeline(room.id))
    }

    @Test fun tombstonesMayAnchorPaginationWithoutBeingDisplayed() = runBlocking {
        cache.replaceDirectory(directory)
        cache.savePage(room.id, PostPage(listOf(post("gone").copy(deleted = true)), "gone"), null, 50)
        assertEquals(Timeline(emptyList(), 50, "gone"), cache.timeline(room.id))
        cache.savePage(room.id, PostPage(listOf(post("old")), null), "gone", 60)
        assertEquals(Timeline(listOf(post("old")), 50), cache.timeline(room.id))
    }

    @Test fun revalidatingTheSecondPageAppliesEditsAndBothKindsOfDeletionBetweenCachedPages() = runBlocking {
        cache.replaceDirectory(directory)
        fun range(newest: Int, oldest: Int) = (newest downTo oldest).map { post("p$it") }
        val head = range(120, 71)
        cache.savePage(room.id, PostPage(head, "p71"), null, 50)
        cache.savePage(room.id, PostPage(range(70, 21), "p21"), "p71", 60)
        cache.savePage(room.id, PostPage(range(20, 1), "p1"), "p21", 70)

        val edited = post("p70").copy(edited = true, text = "Updated")
        val page = listOf(edited, post("p68").copy(deleted = true)) + range(67, 20)
        cache.revalidatePage(room.id, PostPage(page, "p20"), "p71")
        assertEquals(Timeline(head + edited + range(67, 1), 50, "p1"), cache.timeline(room.id))
    }

    @Test fun aGrowingWindowKeepsTheOrderAndKnownEndOfTheTail() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p6", "p5", "p3", "p2", "p1", more = false)
        cache.revalidatePage(room.id, PostPage(listOf(post("p4"), post("p3")), "p3"), "p5")
        val expected = Timeline((6 downTo 1).map { post("p$it") }, 50)
        assertEquals(expected, cache.timeline(room.id))
        cache.revalidatePage(room.id, PostPage(listOf(post("p1")), null), "p3")
        assertEquals(expected.copy(posts = expected.posts - post("p2")), cache.timeline(room.id))
    }

    @Test fun disconnectedHistoryReplacesTheCursorAndAnEmptyPageEndsIt() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p6", "p5", "p4", "gone")
        cache.revalidatePage(room.id, PostPage(listOf(post("p4"), post("p3")), "p3"), "p5")
        val expected = Timeline((6 downTo 3).map { post("p$it") }, 50, "p3")
        assertEquals(expected, cache.timeline(room.id))
        cache.savePage(room.id, PostPage(listOf(post("late")), null), "gone", 60)
        assertEquals(expected, cache.timeline(room.id))
        cache.savePage(room.id, PostPage(listOf(post("p2")), null), "p3", 70)
        assertEquals(Timeline(expected.posts + post("p2"), 50), cache.timeline(room.id))
        cache.revalidatePage(room.id, PostPage(emptyList(), null), "p5")
        assertEquals(Timeline(listOf(post("p6"), post("p5")), 50), cache.timeline(room.id))
    }

    @Test fun staleHistoryCannotRestoreADiscardedPageOrMoveNewerMessagesPastTheAnchor() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p3", "p2", "p1")
        latest("p8", "p7", "p6", time = 80)
        val expected = cache.timeline(room.id)
        cache.revalidatePage(room.id, PostPage(listOf(post("p1")), null), "p2")
        assertEquals(expected, cache.timeline(room.id))
        cache.revalidatePage(room.id, PostPage(listOf(post("p8"), post("p5")), "p5"), "p7")
        assertEquals(expected, cache.timeline(room.id))
    }

    @Test fun newWindowNeverDisplaysAnOldIslandOrAcceptsItsInFlightPage() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p3", "p2")
        latest("p15", "p14", time = 70)
        cache.savePage(room.id, PostPage(listOf(post("p1")), null), "p2", 90)
        assertEquals(Timeline(listOf(post("p15"), post("p14")), 70, "p14"), cache.timeline(room.id))
        latest(more = false, time = 100)
        assertEquals(Timeline(fetchedAt = 100), cache.timeline(room.id))
    }

    @Test fun lostMembershipAndAccountChangesCannotRestoreOldContent() = runBlocking {
        cache.replaceDirectory(directory)
        latest("p1")
        cache.removeChannel(room.id)
        latest("late")
        assertEquals(Timeline(), cache.timeline(room.id))
        cache.replaceDirectory(directory)
        assertEquals(Timeline(), cache.timeline(room.id))
        latest("p2")
        cache.saveNames(mapOf("peer" to "Private name"))
        val nextAccount = directory.copy(selfId = "someone-else")
        cache.replaceDirectory(nextAccount)
        assertEquals(nextAccount, cache.directory())
        assertEquals(Timeline(), cache.timeline(room.id))
    }

    @Test fun emptyDirectoryRemovesMoreChannelsThanFitInOneSqliteParameterList() = runBlocking {
        val many = List(1050) { room.copy(id = "fixture-$it") }
        cache.replaceDirectory(directory.copy(channels = many + room))
        latest("p1")
        cache.replaceDirectory(directory.copy(channels = emptyList()))
        assertEquals(emptyList<ChatChannel>(), cache.directory().channels)
        assertEquals(Timeline(), cache.timeline(room.id))
    }
}

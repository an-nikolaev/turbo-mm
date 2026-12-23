package dev.mmalt

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class ReactionUiTest {
    @get:Rule val compose = createComposeRule()

    private val channel = "c".repeat(26)
    private val me = "u".repeat(26)
    private val other = "v".repeat(26)
    private val id = "p".repeat(26)
    private val post = ChatPost(id, channel, other, "Synthetic", 5, reactions = listOf("heart:$other"))

    @Test fun reactionPillsToggleCountRollbackAndQuickPicker() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val requests = CopyOnWriteArrayList<String>()
        val reply = CompletableDeferred<Unit>()
        val api = MattermostReactions("fake") { request ->
            requests += request.method
            if (request.method == "DELETE") throw IOException("offline")
            reply.await()
            Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        }
        val reader = ReactionReader(scope, api, {})
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalReactions provides reader, LocalReactionUser provides me) {
                        PostReactions(post)
                    }
                }
            }
            val heart = compose.onNodeWithTag("reaction-$id-heart")
            heart.assertIsNotSelected().performClick()
            heart.assertIsSelected().assertTextContains("2", substring = true)
            reply.complete(Unit)
            compose.waitUntil(5000) { reader.state.value[id]?.get("heart:$me")?.pending == false }
            heart.performClick()
            compose.waitUntil(5000) { reader.state.value[id]?.get("heart:$me")?.failed == true }
            compose.onNodeWithTag("reaction-error-$id").assertIsDisplayed().performClick()
            heart.assertIsSelected().assertTextContains("2", substring = true)
            compose.onNodeWithTag("add-reaction-$id").performClick()
            compose.onNodeWithTag("quick-fire").performClick()
            compose.waitUntil(5000) { requests.size == 3 }
            compose.onNodeWithTag("reaction-$id-fire").assertIsSelected()
            assertEquals(listOf("POST", "DELETE", "POST"), requests.toList())
        } finally {
            scope.cancel()
        }
    }

    @Test fun delayedCatalogKeepsUnicodeFrameStableAndUnknownNameAccessible() {
        var catalog by mutableStateOf<EmojiCatalog?>(null)
        var name by mutableStateOf("rocket")
        compose.setContent {
            MaterialTheme { ReactionChip(name, 12, catalog, Modifier) }
        }
        val frame = compose.onNodeWithTag("reaction-frame-rocket", useUnmergedTree = true)
        val waiting = frame.fetchSemanticsNode().size
        compose.runOnIdle { catalog = EmojiCatalog }
        compose.onNodeWithText("🚀", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(waiting, frame.fetchSemanticsNode().size)
        compose.runOnIdle { name = "unavailable_server_emoji" }
        compose.onNodeWithContentDescription("$name, 12", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(":$name:", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun reactionSearchKeepsItsSizeAndFocusWhenTypingAndErasing() {
        val catalog = CustomEmojiIndex(mapOf("prism_demo" to "e".repeat(26)))
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalCustomEmoji provides catalog) {
                    ReactionPicker(post) {}
                }
            }
        }
        val search = compose.onNodeWithTag("emoji-search")
        val dialog = compose.onNode(isDialog())
        fun awaitTag(tag: String) = compose.waitUntil(5000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        search.performClick().performTextInput("rocket")
        awaitTag("emoji-rocket")
        val size = dialog.fetchSemanticsNode().size
        val field = search.fetchSemanticsNode().boundsInRoot
        fun assertStable() {
            search.assertIsFocused()
            assertEquals(size, dialog.fetchSemanticsNode().size)
            assertEquals(field, search.fetchSemanticsNode().boundsInRoot)
        }
        fun changeQuery(query: String) {
            compose.mainClock.autoAdvance = false
            try {
                if (query.isEmpty()) search.performTextClearance() else search.performTextReplacement(query)
                repeat(4) {
                    compose.mainClock.advanceTimeByFrame()
                    assertStable()
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
        changeQuery("rocketzzzzzzz")
        compose.waitUntil(5000) {
            compose.onAllNodesWithText(UiStrings.English.noEmoji).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("emoji-rocket").assertDoesNotExist()
        assertStable()
        changeQuery("rocket")
        awaitTag("emoji-rocket")
        assertStable()
        val available = hasTestTag("emoji-prism_demo") and isEnabled()
        for (query in listOf("", "п", "пр", "при", "пр", "п", "")) {
            changeQuery(query)
            compose.waitUntil(5000) { compose.onAllNodes(available).fetchSemanticsNodes().isNotEmpty() }
            if (query.isEmpty()) awaitTag("quick-fire")
            assertStable()
        }
    }

    @Test fun sharedEmojiSearchReturnsUnicodeForTheComposer() {
        var selected by mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                if (selected == null) EmojiPicker(onDismiss = {}, onPick = { selected = it })
            }
        }
        compose.onNodeWithTag("emoji-search").performTextInput("rocket")
        compose.waitUntil(5000) { compose.onAllNodesWithTag("emoji-rocket").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("emoji-rocket").performClick()
        compose.runOnIdle { assertEquals("🚀", selected) }
    }

    @Test fun versionFourKeepsPostsPositionsAndExtrasAndCanStoreReactions() = checkUpgrade(4)

    @Test fun versionSixAlsoKeepsReactionsAndFollowing() = checkUpgrade(6)

    @Test fun versionSevenKeepsCaptionsAndCanCacheFilesAndParticipants() = checkUpgrade(7)

    private fun checkUpgrade(version: Int) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "reaction-upgrade-${UUID.randomUUID()}.db"
        val position = ReadPosition(channel, id, 5, 3, 1)
        val chat = ChatChannel(channel, ChannelKind.Public, "Synthetic", 5)
        val first = when (version) {
            4 -> post.copy(reactions = emptyList())
            6 -> post.copy(following = true)
            else -> post.copy(following = true, otherFiles = 1)
        }
        suspend fun withDatabase(block: suspend (ChatDatabase) -> Unit) {
            val db = ChatDatabase.open(context, name)
            try { block(db) } finally { db.close() }
        }
        try {
            // Freeze the old schema independently of the current Room entities.
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                legacy.execSQL("""CREATE TABLE directory (selfId TEXT NOT NULL, fetchedAt INTEGER NOT NULL,
                    slot INTEGER PRIMARY KEY NOT NULL, username TEXT NOT NULL)""")
                legacy.execSQL("""CREATE TABLE channels (id TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL,
                    title TEXT NOT NULL, updatedAt INTEGER NOT NULL, peerId TEXT, teamName TEXT NOT NULL,
                    teamId TEXT NOT NULL, totalCount INTEGER NOT NULL, totalRootCount INTEGER NOT NULL,
                    teamSlug TEXT NOT NULL, slug TEXT NOT NULL)""")
                legacy.execSQL("CREATE TABLE profiles (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL)")
                legacy.execSQL("""CREATE TABLE timelines (channelId TEXT NOT NULL PRIMARY KEY, fetchedAt INTEGER NOT NULL,
                    cursor TEXT, FOREIGN KEY(channelId) REFERENCES channels(id) ON DELETE CASCADE)""")
                legacy.execSQL("""CREATE TABLE extras (cacheKey TEXT NOT NULL, part INTEGER NOT NULL,
                    data BLOB NOT NULL, PRIMARY KEY(cacheKey, part))""")
                legacy.execSQL("""CREATE TABLE read_positions (channelId TEXT NOT NULL PRIMARY KEY, postId TEXT NOT NULL,
                    readAt INTEGER NOT NULL, serverAt INTEGER NOT NULL, seen INTEGER NOT NULL,
                    FOREIGN KEY(channelId) REFERENCES channels(id) ON DELETE CASCADE)""")
                legacy.execSQL("""CREATE TABLE posts (
                    ordinal INTEGER NOT NULL, id TEXT NOT NULL, channelId TEXT NOT NULL, userId TEXT NOT NULL,
                    text TEXT NOT NULL, createdAt INTEGER NOT NULL, edited INTEGER NOT NULL, reply INTEGER NOT NULL,
                    deleted INTEGER NOT NULL, system INTEGER NOT NULL, authorOverride TEXT NOT NULL, rootId TEXT NOT NULL,
                    replyCount INTEGER NOT NULL, imageIds TEXT NOT NULL, PRIMARY KEY(channelId, id),
                    FOREIGN KEY(channelId) REFERENCES channels(id) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                legacy.execSQL("CREATE INDEX index_posts_channelId_ordinal ON posts (channelId, ordinal)")
                legacy.execSQL("INSERT INTO directory VALUES (?,123,0,'')", arrayOf(me))
                legacy.execSQL("INSERT INTO channels VALUES (?,'Public','Synthetic',5,NULL,'','',0,0,'','')", arrayOf(channel))
                legacy.execSQL("INSERT INTO timelines VALUES (?,123,?)", arrayOf(channel, id))
                legacy.execSQL("INSERT INTO posts VALUES (0,?,?,?,'Synthetic',5,0,0,0,0,'','',0,'')", arrayOf(id, channel, other))
                legacy.execSQL("INSERT INTO read_positions VALUES (?,?,5,3,1)", arrayOf(channel, id))
                legacy.execSQL("INSERT INTO extras VALUES ('test',0,?)", arrayOf("retained".toByteArray()))
                if (version >= 6) {
                    legacy.execSQL("ALTER TABLE posts ADD COLUMN reactions TEXT NOT NULL DEFAULT ''")
                    legacy.execSQL("ALTER TABLE posts ADD COLUMN following INTEGER")
                    legacy.execSQL("UPDATE posts SET reactions = ?, following = 1", arrayOf("heart:$other"))
                }
                if (version == 7) {
                    legacy.execSQL("ALTER TABLE channels ADD COLUMN generatedTitle TEXT")
                    legacy.execSQL("ALTER TABLE posts ADD COLUMN caption TEXT")
                    legacy.execSQL("ALTER TABLE posts ADD COLUMN otherFiles INTEGER NOT NULL DEFAULT 0")
                    legacy.execSQL("UPDATE posts SET otherFiles = 1")
                }
                legacy.version = version
            }
            withDatabase { db ->
                val cache = RoomChatCache(db)
                assertEquals(Directory(listOf(chat), me, 123), cache.directory())
                assertEquals(first, cache.cachedPost(id))
                assertEquals(listOf(position), cache.positions())
                assertEquals("retained", cache.read("test"))
                cache.saveReaction(channel, id, "heart:$other", true)
                cache.saveReaction(channel, id, "+1:$me", true)
                cache.saveReaction(channel, id, "+1:$me", false)
            }
            withDatabase { db ->
                val cache = RoomChatCache(db)
                val updated = post.copy(following = first.following, otherFiles = first.otherFiles)
                assertEquals(updated, cache.cachedPost(id))
                if (version == 7) {
                    val file = Attachment("f".repeat(26), "hello, мир.pdf", 111)
                    val current = updated.copy(files = listOf(file), participantIds = listOf(other, me),
                        participantCount = 2, replyCount = 5)
                    cache.savePage(channel, PostPage(listOf(current), id), null, 124)
                    assertEquals(current, cache.cachedPost(id))
                }
                cache.removeChannel(channel)
                cache.saveReaction(channel, id, "+1:$me", true)
                assertNull(cache.cachedPost(id))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}

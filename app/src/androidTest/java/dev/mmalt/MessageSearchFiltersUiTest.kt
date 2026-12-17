package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MessageSearchFiltersUiTest {
    @get:Rule val compose = createComposeRule()
    private val self = "s".repeat(26)
    private val channel = "c".repeat(26)
    private val saved = "b".repeat(26)
    private val root = "r".repeat(26)
    private val file = "f".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Test", 1)), self)

    @Test fun savedSearchReplaysAndCanBeRemovedWithoutExecutingAgain() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        var calls = 0
        val search = MessageSearch(scope, MattermostSearch("fake") {
            calls++
            """{"order":[],"posts":{}}"""
        }, {})
        try {
            search.updateDirectory(directory)
            compose.setContent { MessageSearchScreen(search, directory, {}, {}) }
            compose.onNodeWithTag("search-query").performTextInput("week")
            compose.onNodeWithTag("search-scope").performScrollTo().performClick()
            compose.onNodeWithTag("search-scope-Links").performClick()
            compose.waitUntil(5000) { search.saved.state.value.ready }
            compose.onNodeWithTag("save-search").performClick()
            compose.onNodeWithTag("search-clear").performClick()
            compose.onNodeWithTag("search-saved-0").performClick()
            compose.waitUntil(5000) { search.state.value.fetchedAt != 0L }
            assertEquals("week", search.state.value.query)
            assertEquals(SearchScope.Links, search.state.value.filters.scope)
            compose.onNodeWithTag("search-clear").performClick()
            compose.onNodeWithTag("search-unsave-0").performClick()
            compose.onNodeWithTag("search-saved-0").assertDoesNotExist()
            assertEquals(1, calls)
        } finally { scope.cancel() }
    }

    @Test fun submitBlankBookmarkSearchSelectFilesAndOpenSavedReply() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val bookmarks = BookmarkReader(scope, MattermostBookmarks("fake") {
            """{"order":["$saved","$self"],"posts":{
                "$saved":{"channel_id":"$channel","id":"$saved","user_id":"$self","root_id":"$root",
                    "create_at":5,"message":"Report","file_ids":["$file"],
                    "metadata":{"files":[{"id":"$file","name":"report.pdf"}]}},
                "$self":{"channel_id":"$channel","id":"$self","user_id":"$self","create_at":6,"message":"Text"}
            }}"""
        }, {})
        val search = MessageSearch(scope, MattermostSearch("fake") { error("Unexpected search") }, {}, bookmarks = bookmarks)
        var opened: ChatPost? = null
        try {
            search.updateDirectory(directory)
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    MessageSearchScreen(search, directory, {}, { opened = it })
                }
            }
            val submit = compose.onNodeWithTag("search-submit")
            submit.assertIsNotEnabled()
            compose.onNodeWithTag("search-bookmarked").assertTextContains("Bookmarked").performClick()
            submit.assertIsEnabled().performClick()
            compose.waitUntil(5000) { search.state.value.posts.size == 2 }
            compose.onNodeWithTag("search-type").performClick()
            compose.onNodeWithTag("search-type-Files").performClick()
            compose.waitUntil(5000) { search.state.value.posts.size == 1 }
            compose.onNodeWithTag("search-result-$self").assertDoesNotExist()
            compose.onNodeWithTag("search-result-$saved").assertTextContains("report.pdf").performClick()
            compose.runOnIdle { assertEquals(root, opened?.rootId) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun offlineScopePrecedesLimitAndIncludesSeparateSavedRepliesButNotTombstones() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val cache = RoomChatCache(db)
            cache.replaceDirectory(directory)
            val old = ChatPost(saved, channel, self, "needle", 1)
            val reply = old.copy(id = file, rootId = root, reply = true, createdAt = 2)
            val gone = old.copy(id = root)
            val noise = List(302) { old.copy(id = it.toString().padStart(26, 'p'), createdAt = 500L - it) }
            cache.savePage(channel, PostPage(noise + gone.copy(deleted = true) + old, null), null, 1)
            val source = LocalSearchSource(directory, SearchFilters(bookmarked = true), setOf(saved, file, root),
                listOf(gone, reply))
            assertEquals(listOf(reply, old), cache.searchLocal("needle", source).posts)
            assertEquals(emptyList<ChatPost>(), cache.searchLocal("", source.copy(bookmarkIds = emptySet())).posts)
        } finally {
            db.close()
        }
    }
}

package dev.mmalt

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class SearchNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val self = "s".repeat(26)
    private val peer = "u".repeat(26)
    private val channel = "c".repeat(26)
    private val dm = "d".repeat(26)
    private val directory = Directory(listOf(
        ChatChannel(channel, ChannelKind.Public, "Mobile", 20, slug = "mobile"),
        ChatChannel(dm, ChannelKind.Direct, "DM", 10, peerId = peer)),
        self, 10, names = mapOf(peer to "@alex"), username = "sam")

    @Test fun authorAndChannelSuggestionsUseTheWholeRemainingViewportAsItResizes() {
        val users = List(20) { it.toString().padStart(26, 'u') }
        val rows = users.mapIndexed { index, user ->
            ChatChannel(index.toString().padStart(26, 'd'), ChannelKind.Direct, "DM", index.toLong(), peerId = user)
        }
        val chats = directory.copy(channels = rows, names = users.associateWith { "@name" })
        val query = mutableStateOf("from:")
        val height = mutableStateOf(310.dp)
        compose.setContent {
            Box(Modifier.height(height.value)) {
                SearchSuggestions(TextFieldValue(query.value, TextRange(query.value.length)), chats, true) { _, _ -> }
            }
        }
        val list = compose.onNodeWithTag("search-suggestions")
        for (key in listOf("from:", "in:")) {
            compose.runOnIdle { query.value = key; height.value = 310.dp }
            list.assertHeightIsEqualTo(310.dp)
            compose.runOnIdle { height.value = 133.dp }
            list.assertHeightIsEqualTo(133.dp).performScrollToIndex(12)
        }
    }

    @Test fun chooseFiltersByHandReplayLocalHistoryAndClearWithoutServerRequests() {
        val calls = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, AccountApi("fake") { calls.incrementAndGet(); "[]" }, TypingSender(), {})
        val api = MattermostSearch("fake") { calls.incrementAndGet(); """{"order":[],"posts":{}}""" }
        val queries = mutableListOf<String>()
        val reader = MessageSearch(scope, api, {}, localSearch = { query, _ ->
            queries.add(query)
            LocalMatches(emptyList(), emptyMap())
        })
        try {
            reader.updateDirectory(directory)
            compose.setContent {
                CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                    MessageSearchScreen(reader, directory, {}, {})
                }
            }
            fun click(tag: String) = compose.onNodeWithTag(tag).performClick()
            compose.onNodeWithTag("search-local").assertTextContains("Online")
            compose.onNodeWithTag("search-mode-hint").assertTextContains(UiStrings.English.searchHint)
            click("search-local")
            compose.onNodeWithTag("search-local").assertTextContains("Offline")
            compose.onNodeWithTag("search-mode-hint").assertTextContains(UiStrings.English.localSearchHint)
            click("search-filter-from")
            compose.onNodeWithTag("search-option-$self").assertIsDisplayed()
            click("search-option-$peer")
            click("search-filter-in")
            click("search-option-$channel")
            click("search-filter-before")
            compose.onNodeWithTag("search-calendar").assertIsDisplayed()
            val field = compose.onNodeWithTag("search-query")
            field.performTextInput("2026-12-16")
            field.assertTextContains("from:alex in:mobile before:2026-12-16").performImeAction()
            compose.waitUntil(5000) { reader.state.value.fetchedAt > 0 }
            click("search-clear")
            click("search-recent-0")
            compose.waitUntil(5000) { reader.state.value.fetchedAt > 0 }
            field.assertTextContains("from:alex in:mobile before:2026-12-16")
            assertEquals(List(2) { "from:$peer in:$channel before:2026-12-16" }, queries)
            click("search-clear")
            click("search-clear-history")
            compose.onNodeWithTag("recent-searches").assertDoesNotExist()
            assertEquals(0, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun toggleRestoresEachResultListAtItsOwnPositionAndSubmitRefreshesOnlyThatMode() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val calls = AtomicInteger()
        val reads = AtomicInteger()
        val online = List(40) { it.toString().padStart(26, 'p') }
        val cached = List(40) { ChatPost(it.toString().padStart(26, 'l'), channel, self, "Offline $it", 90L - it) }
        val api = MattermostSearch("fake") {
            calls.incrementAndGet()
            val order = online.joinToString { "\"$it\"" }
            val posts = online.joinToString {
                """"$it":{"id":"$it","channel_id":"$channel","user_id":"$self","message":"Online","create_at":1}"""
            }
            """{"order":[$order],"posts":{$posts}}"""
        }
        val reader = MessageSearch(scope, api, {}, localSearch = { _, _ ->
            reads.incrementAndGet()
            LocalMatches(cached, emptyMap())
        })
        try {
            reader.updateDirectory(directory)
            reader.edit("result")
            reader.submit()
            compose.setContent { MessageSearchScreen(reader, directory, {}, {}) }
            compose.waitUntil(5000) { reader.state.value.posts.size == online.size }
            val toggle = compose.onNodeWithTag("search-local")
            val list = compose.onNodeWithTag("search-results")
            fun top(id: String) = compose.onNodeWithTag("search-result-$id")
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
            list.performScrollToIndex(22)
            val remoteTop = top(online[22])
            toggle.performClick()
            compose.waitUntil(5000) { reader.state.value.posts == cached }
            list.performScrollToIndex(15)
            val localTop = top(cached[15].id)
            toggle.performClick()
            assertEquals(remoteTop, top(online[22]), 1f)
            toggle.performClick()
            assertEquals(localTop, top(cached[15].id), 1f)
            toggle.performClick()
            assertEquals(1, calls.get())
            assertEquals(1, reads.get())
            compose.onNodeWithTag("search-submit").performClick()
            compose.waitUntil(5000) { calls.get() == 2 && !reader.state.value.loading }
            top(online.first())
            toggle.performClick()
            assertEquals(localTop, top(cached[15].id), 1f)
            assertEquals(1, reads.get())
        } finally {
            scope.cancel()
        }
    }

    @Test fun systemBackFromTwoResultsKeepsRealReaderAtTheSamePositionAndDoesNotSearchAgain() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val posts = List(48) { ChatPost(it.toString().padStart(26, 'p'), channel, self, "Synthetic $it", 90L - it) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "search-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val calls = AtomicInteger()
        val bookmarkPages = AtomicInteger()
        val mentionPages = AtomicInteger()
        val profile = AccountApi("fake") { """{"id":"$self","username":"sam"}""" }
        val page = org.json.JSONObject().apply {
            put("order", org.json.JSONArray(posts.map { it.id }))
            put("posts", org.json.JSONObject().apply {
                for (post in posts) put(post.id, org.json.JSONObject().put("id", post.id)
                    .put("channel_id", channel).put("user_id", self).put("message", "@sam ${post.text}")
                    .put("create_at", post.createdAt))
            })
        }.toString()
        val saved = org.json.JSONArray(posts.map {
            org.json.JSONObject().put("category", "flagged_post").put("name", it.id)
        }).toString()
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("Offline") }.build()
        val source = object : ChatSource {
            override suspend fun directory() = directory
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) = PostPage(posts, null)
            override suspend fun post(id: String) = posts.first { it.id == id }
        }
        val http = ChatHttp { _, _ -> throw IOException("Offline") }
        val reader = ChatController(scope, source, cache, {}, createFeatures = { session ->
            val search = MessageSearch(session, MattermostSearch("fake") { error("Expected local search") }, {},
                localSearch = { _, _ ->
                    calls.incrementAndGet()
                    LocalMatches(posts, emptyMap())
                }, history = cache)
            ReaderFeatures(SidebarReader(session, http, cache, {}), ThreadReader(session, http, cache, {}),
                ChatMedia(context, client, "fake") {}, search = search,
                people = PeopleReader(session, profile, TypingSender(), {}),
                bookmarks = BookmarkReader(session, MattermostBookmarks("fake") {
                    if (it.url.pathSegments.last() == "flagged_post") saved
                    else { bookmarkPages.incrementAndGet(); page }
                }, {}),
                mentions = MentionsReader(session, profile, {}, MattermostSearch("fake") {
                    mentionPages.incrementAndGet()
                    page
                }))
        })
        val search = reader.features!!.search!!
        try {
            compose.setContent { ReaderScreen(reader, reader.state.collectAsState().value) {} }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.state.value.directory.selfId == self }
            compose.onNodeWithTag("tab-chats").assertIsSelected()
            compose.onNodeWithTag("menu").assertDoesNotExist()
            compose.onNodeWithTag("add-chat").performClick()
            compose.onNodeWithTag("new-chat").assertIsDisplayed().performClick()
            compose.onNodeWithTag("people-dialog").assertIsDisplayed()
            compose.runOnIdle { reader.features!!.people!!.dialog = null }
            assertEquals(0, mentionPages.get())
            assertEquals(0, bookmarkPages.get())
            compose.onNodeWithTag("tab-search").performClick()
            compose.onNodeWithTag("search-local").performClick()
            val field = compose.onNodeWithTag("search-query")
            field.performTextInput("Synthetic")
            field.performImeAction()
            compose.waitUntil(5000) { search.state.value.posts.size == posts.size }
            compose.onNodeWithTag("search-results").performScrollToIndex(30)
            compose.onNodeWithTag("tab-profile").performClick()
            compose.onNodeWithTag("profile-screen").assertIsDisplayed()
            compose.onNodeWithTag("settings").performScrollTo().performClick()
            compose.onNodeWithTag("settings-back").performClick()
            compose.onNodeWithTag("tab-bookmarks").performClick()
            compose.waitUntil(5000) { reader.features!!.bookmarks!!.state.value.posts.size == posts.size }
            compose.onNodeWithTag("bookmark-list").performScrollToIndex(21)
            compose.onNodeWithTag("tab-mentions").performClick()
            compose.waitUntil(5000) { reader.features!!.mentions!!.state.value.hits.size == posts.size }
            compose.onNodeWithTag("mentions-list").performScrollToIndex(18)
            for ((tab, row) in listOf("mentions" to "mention-${posts[18].id}", "bookmarks" to "bookmark-${posts[21].id}")) {
                compose.onNodeWithTag("tab-$tab").performClick()
                compose.onNodeWithTag(row).assertIsDisplayed().performClick()
                compose.waitUntil(5000) { reader.state.value.selected?.id == channel }
                compose.onNodeWithTag("bottom-tabs").assertDoesNotExist()
                compose.onNodeWithTag("chat-back").performClick()
                compose.onNodeWithTag("tab-$tab").assertIsSelected()
                compose.onNodeWithTag(row).assertIsDisplayed()
            }
            assertEquals(1, mentionPages.get())
            assertEquals(1, bookmarkPages.get())
            compose.onNodeWithTag("tab-search").performClick()
            for (index in 30..31) {
                val row = compose.onNodeWithTag("search-result-${posts[index].id}")
                row.assertIsDisplayed()
                // Exercise both a settled visit and an immediate return while opening the result.
                val interrupt = index == 31
                if (interrupt) compose.mainClock.autoAdvance = false
                try {
                    row.performClick()
                    if (interrupt) compose.mainClock.advanceTimeBy(64)
                    compose.waitUntil(5000) { reader.state.value.selected?.id == channel }
                    compose.onNodeWithTag("chat-back").assertIsDisplayed()
                    row.assertDoesNotExist()
                    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                    if (interrupt) compose.mainClock.advanceTimeBy(64)
                    compose.onNodeWithTag("chat-back").assertDoesNotExist()
                    compose.onNodeWithTag("tab-search").assertIsSelected()
                    row.assertExists()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
                row.assertIsDisplayed()
                field.assertTextContains("Synthetic")
                assertEquals(30, search.position.first)
                assertEquals(1, calls.get())
            }
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("tab-chats").assertIsSelected()
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }
}

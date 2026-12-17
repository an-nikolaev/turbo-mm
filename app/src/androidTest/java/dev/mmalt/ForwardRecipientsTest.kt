package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ForwardRecipientsTest {
    @get:Rule val compose = createComposeRule()
    private val self = "m".repeat(26)
    private val alex = "a".repeat(26)
    private val dm = "d".repeat(26)
    private val room = ChatChannel("r".repeat(26), ChannelKind.Public, "Room", 30, slug = "room")
    private val post = ChatPost("p".repeat(26), room.id, self, "Original text", 30)

    @Test fun selfComesFirstAndAnExistingDmWorksWhenSearchIsOffline() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val api = AccountApi("fake") { request ->
            check(request.url.encodedPath.endsWith("/users/search"))
            throw IOException("Offline")
        }
        val people = PeopleReader(scope, api, TypingSender(), {})
        val directory = Directory(listOf(room, ChatChannel(dm, ChannelKind.Direct, "Alex", 5, peerId = alex)),
            self, names = mapOf(alex to "Alex"), username = "tester")
        val opened = mutableListOf<Pair<String, String?>>()
        try {
            compose.runOnIdle { people.update(directory, null) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                        ForwardDialog(directory, {}) { channel, peer -> opened += channel to peer; true }
                    }
                }
            }
            val first = compose.onNodeWithTag("forward-user-$self").assertTextContains("You").assertIsDisplayed()
            val second = compose.onNodeWithTag("forward-user-$alex").assertTextContains("Alex")
            assertTrue(first.fetchSemanticsNode().boundsInRoot.bottom <= second.fetchSemanticsNode().boundsInRoot.top)
            compose.onNodeWithTag("forward-filter").performTextInput("@alex")
            compose.waitUntil(5000) { compose.onAllNodesWithTag("forward-error").fetchSemanticsNodes().isNotEmpty() }
            first.assertDoesNotExist()
            second.assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf(dm to alex), opened) }
        } finally {
            scope.cancel()
        }
    }

    @Test fun newUserCreatesDmOnlyOnSelectionAndRetriesOnlyDirectoryLookup() = exerciseForward(alex)
    @Test fun selfCanReceiveAForwardBeforeTheFirstConversation() = exerciseForward(self)

    private fun exerciseForward(recipient: String) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "forward-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val created = CopyOnWriteArrayList<String>()
        val allowRefresh = AtomicBoolean(false)
        val destination = if (recipient == self) ChatChannel(dm, ChannelKind.Direct, "", 10, generatedTitle = GeneratedTitle.Self)
            else ChatChannel(dm, ChannelKind.Direct, "Alex", 10, peerId = recipient)
        val source = object : ChatSource {
            override suspend fun directory(): Directory {
                if (created.isNotEmpty() && !allowRefresh.get()) throw IOException("Offline")
                return Directory(if (created.isEmpty()) listOf(room) else listOf(room, destination), self, 30, username = "me")
            }
            override suspend fun names(userIds: List<String>) = mapOf(alex to "Alex")
            override suspend fun posts(channelId: String, before: String?) = PostPage(emptyList(), null)
        }
        val api = AccountApi("fake") { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            when (request.url.encodedPath.removePrefix("/api/v4")) {
                "/users/search" -> {
                    assertEquals("alex", JSONObject(body).getString("term"))
                    """[{"id":"$alex","username":"alex","first_name":"Alex"}]"""
                }
                "/channels/direct" -> {
                    created += body
                    """{"id":"$dm","type":"D","name":"${self}__$recipient"}"""
                }
                else -> error("Unexpected account request")
            }
        }
        val http = ChatHttp { _, _ -> throw IOException("Offline") }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("No network") }.build()
        val reader = ChatController(scope, source, cache, {}, createFeatures = { session ->
            ReaderFeatures(SidebarReader(session, http, cache, {}), ThreadReader(session, http, cache, {}),
                ChatMedia(context, client, "fake") {},
                composer = MessageComposer(session, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {}),
                people = PeopleReader(session, api, TypingSender(), {}))
        })
        val tools = PostTools(reader) { "$SERVER/example/pl/${it.id}" }
        val people = reader.features!!.people!!
        try {
            compose.setContent {
                val directory = reader.state.collectAsState().value.directory
                SideEffect { people.update(directory, null) }
                MaterialTheme {
                    CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English) {
                        PostToolHost(tools, directory)
                    }
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.state.value.directory.channels.isNotEmpty() }
            compose.runOnIdle { reader.open(room); tools.select(post, "Me", PostTool.Forward) }
            if (recipient != self) compose.onNodeWithTag("forward-filter").performTextInput("@alex")
            val tag = "forward-user-$recipient"
            compose.waitUntil(5000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(created.isEmpty())
            compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("forward-error").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(room.id, reader.state.value.selected?.id)
            assertEquals(JSONArray(listOf(self, recipient)).toString(), created.single())
            assertNull(cache.readDraft(MessageTarget(dm)))
            allowRefresh.set(true)
            compose.onNodeWithTag(tag).performClick()
            compose.waitUntil(5000) { reader.state.value.selected?.id == dm }
            compose.onNodeWithTag("forward-filter").assertDoesNotExist()
            assertEquals(1, created.size)
            val stored = withTimeout(5000) {
                while (cache.readDraft(MessageTarget(dm)) == null) delay(30)
                cache.readDraft(MessageTarget(dm))!!.draft
            }
            assertTrue(stored.text.contains(post.text))
            assertTrue(stored.text.contains("/pl/${post.id}"))
            assertNull(stored.pendingId)
            assertTrue(cache.queued().isEmpty())
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }
}

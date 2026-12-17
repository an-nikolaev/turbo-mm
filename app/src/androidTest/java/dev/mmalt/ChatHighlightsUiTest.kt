package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class ChatHighlightsUiTest {
    @get:Rule val compose = createComposeRule()

    private val chat = ChatChannel("dm", ChannelKind.Direct, "Peer", 10)
    private val directory = Directory(listOf(chat), "me")
    private val message = ChatPost("m", chat.id, "peer", "Preview", 10)

    @Test fun previewDoesNotReadAndSwipesMatchButtons() {
        val actions = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                AppTheme {
                    CatchUpCard(UnreadChat(chat, ChatBadge(unread = 1)), directory,
                        ChatPreview(Timeline(listOf(message)), loading = false), emptySet(),
                        onSkip = { actions += "skip" }, onRead = { actions += "read" }, onOpen = { actions += "open" })
                }
            }
        }
        compose.onNodeWithText("Preview").assertIsDisplayed()
        compose.runOnIdle { assertTrue(actions.isEmpty()) }
        val card = compose.onNodeWithTag("catch-up-card")
        card.performTouchInput { swipeLeft() }
        card.performTouchInput { swipeRight() }
        compose.onNodeWithTag("catch-up-open").performClick()
        compose.onNodeWithTag("catch-up-skip").performClick()
        compose.onNodeWithTag("catch-up-read").performClick()
        compose.runOnIdle { assertEquals(listOf("skip", "read", "open", "skip", "read"), actions) }
    }

    @Test fun longPreviewScrollsThroughMarkdownAndAttachmentsWithoutReading() {
        val text = "Long paragraph. ".repeat(65) + "\n\n**Last words**"
        readMarkdown(text)
        val file = Attachment("f".repeat(26), "report.pdf")
        val posts = listOf(
            message.copy(text = text),
            message.copy(id = "bot", text = "", cardsJson = """[{"title":"Bot link","title_link":"~target"}]""",
                files = listOf(file), otherFiles = 1),
            message.copy(id = "photo", text = "", imageIds = listOf("i".repeat(26))),
        )
        val links = mutableListOf<ChatLink>()
        compose.setContent {
            CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalChatLink provides { links += it }) {
                AppTheme {
                    CatchUpCard(UnreadChat(chat, ChatBadge(unread = 3)), directory,
                        ChatPreview(Timeline(posts), loading = false), emptySet(),
                        onSkip = { error("Skipped") }, onRead = { error("Read") }, onOpen = { error("Opened") })
                }
            }
        }
        compose.onNodeWithText("Last words").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Bot link").performScrollTo().performTouchInput { click() }
        compose.onNodeWithTag("file-${file.id}").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(UiStrings.English.image).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(ChatLink.Channel("target")), links) }
    }

    @Test fun linksUseCardWorkspaceAndBackRestoresUnreadCardAfterPendingRead() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val first = ChatChannel("a".repeat(26), ChannelKind.Public, "A", 50,
            teamId = "t".repeat(26), slug = "first", totalRootCount = 1)
        val card = first.copy(id = "b".repeat(26), title = "B", updatedAt = 40, slug = "second")
        val target = first.copy(id = "c".repeat(26), title = "Target", updatedAt = 30, slug = "target")
        val twin = target.copy(id = "d".repeat(26), title = "Other team", teamId = "v".repeat(26))
        val rooms = Directory(listOf(first, card, twin, target), "s".repeat(26), 1)
        val peer = "u".repeat(26)
        val dest = ChatPost("z".repeat(26), target.id, peer, "Destination", 30)
        val text = "~target\n\n[Post]($SERVER/team/pl/${dest.id})\n\n[Document](https://example.org/page)"
        readMarkdown(text)
        val posts = listOf(ChatPost("p".repeat(26), first.id, peer, "First card", 50),
            ChatPost("q".repeat(26), card.id, peer, text, 40), dest)
        val source = object : ChatSource {
            override suspend fun directory() = rooms
            override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
            override suspend fun posts(channelId: String, before: String?) =
                PostPage(posts.filter { it.channelId == channelId }, null)
            override suspend fun post(id: String) = posts.single { it.id == id }
        }
        val http = ChatHttp { path, _ ->
            when {
                path.endsWith("/channels/categories") -> """{"categories":[]}"""
                path.endsWith("/channels/members") -> """[
                    {"channel_id":"${first.id}","msg_count_root":0,"last_viewed_at":12},
                    {"channel_id":"${card.id}","msg_count_root":0,"last_viewed_at":12}]"""
                else -> throw IOException("Offline")
            }
        }
        val views = CopyOnWriteArrayList<String>()
        val receipts = object : ReadReceipts {
            override suspend fun channel(channelId: String): Long { views += channelId; return 50 }
            override suspend fun thread(teamId: String, rootId: String, through: Long) { views += rootId }
        }
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("Offline") }.build()
        val reader = ChatController(parent, source, cache, {}, receipts = receipts, createFeatures = { scope ->
            ReaderFeatures(SidebarReader(scope, http, cache, {}), ThreadReader(scope, http, cache, {}),
                ChatMedia(context, client, "fake") {})
        })
        val external = mutableListOf<String>()
        val browser = object : UriHandler { override fun openUri(uri: String) { external += uri } }
        fun shown(text: String): SemanticsNodeInteraction {
            compose.waitUntil(5000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
            return compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        try {
            cache.replaceDirectory(rooms)
            posts.forEach { cache.savePage(it.channelId, PostPage(listOf(it), null), null, 60) }
            compose.setContent {
                CompositionLocalProvider(LocalUriHandler provides browser, LocalStrings provides UiStrings.English) {
                    ReaderScreen(reader, reader.state.collectAsState().value) {}
                }
            }
            compose.runOnIdle { reader.resume() }
            compose.waitUntil(5000) { reader.features!!.sidebar.state.value.badges[card.id]?.unread == 1L }
            compose.onNodeWithTag("catch-up").performClick()
            shown("First card")
            compose.onNodeWithTag("catch-up-read").performClick()
            val link = shown("~target")
            compose.onNodeWithTag("catch-up-undo").assertIsDisplayed()
            assertTrue(views.isEmpty())
            link.performTouchInput { click() }
            compose.waitUntil(5000) { reader.state.value.selected?.id == target.id && views.isNotEmpty() }
            compose.onNodeWithTag("catch-up-card").assertDoesNotExist()
            compose.onNodeWithTag("chat-back").performClick()
            shown("Document").performTouchInput { click() }
            shown("Post").performTouchInput { click() }
            compose.waitUntil(5000) { reader.state.value.focusPost == dest.id }
            compose.onNodeWithTag("post-${dest.id}").assertIsDisplayed()
            compose.onNodeWithTag("chat-back").performClick()
            shown("~target")
            assertEquals(listOf("https://example.org/page"), external)
            assertEquals(listOf(first.id), views.toList())
        } finally {
            withContext(Dispatchers.Main.immediate) { reader.stop() }
            parent.cancel()
            db.close()
        }
    }

    @Test fun roomWindowsAreScopedToCurrentAccountAndSkipPrivateTombstones() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val cache = RoomChatCache(db)
            val public = ChatChannel("room", ChannelKind.Public, "Room", 20)
            cache.replaceDirectory(directory.copy(channels = listOf(chat, public)))
            cache.saveNames(mapOf("peer" to "Name"))
            val page = listOf(message, message.copy(id = "own", createdAt = 9, userId = "me"),
                message.copy(id = "deleted", createdAt = 8), message.copy(id = "reply", createdAt = 7, rootId = "m", reply = true),
                message.copy(id = "disappearing", createdAt = 6, caption = PostCaption.Disappearing))
            cache.savePage(chat.id, PostPage(page, null), null, 15)
            cache.clearPost(chat.id, "deleted")
            cache.savePage(public.id, PostPage(listOf(message.copy(channelId = public.id)), null), null, 25)
            val direct = cache.highlights("me")
            assertEquals(listOf(message), direct.posts)
            assertEquals("Name", direct.names["peer"])
            assertTrue(cache.highlights("different").posts.isEmpty())
            assertTrue(cache.highlights("different", chat.id).posts.isEmpty())
            assertEquals(listOf("own", "m"),
                cache.highlights("me", chat.id).unreadPreview(chat.id, 0, false).posts.map { it.id })
            cache.clearPost(chat.id, "m")
            assertEquals(listOf("own"),
                cache.highlights("me", chat.id).unreadPreview(chat.id, 0, true).posts.map { it.id })
            val oldRoot = message.copy(id = "old", createdAt = 1)
            val reply = message.copy(id = "recent", createdAt = 100, reply = true, rootId = "old")
            val gap = List(34) { message.copy(id = "member$it", membership = true, system = true, createdAt = 99L - it) }
            cache.savePage(chat.id, PostPage(listOf(reply) + gap + oldRoot, null), null, 101)
            cache.clearPost(chat.id, oldRoot.id)
            assertTrue(cache.highlights("me", chat.id).unreadPreview(chat.id, 0, true).posts.isEmpty())
            cache.removeChannel(chat.id)
            assertTrue(cache.highlights("me").posts.isEmpty())
        } finally {
            db.close()
        }
    }
}

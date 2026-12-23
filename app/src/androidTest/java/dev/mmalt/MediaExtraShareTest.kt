package dev.mmalt

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class MediaExtraShareTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = Uri.parse("content://example.documents/shared/42")
    private val second = Uri.parse("content://example.documents/shared/43")
    private fun share(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        clipData = ClipData("Image", arrayOf("image/png"), ClipData.Item(uri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_STREAM, uri)
    }

    @Test fun clipboardAndShareGuardAuthoritySchemeItemCountAndActualGrants() {
        val intent = share(file)
        assertEquals(listOf(file), parseSharedContent(intent)?.files)
        assertFalse(context.canReadSharedFile(file))
        assertEquals(listOf(file), intent.clipData!!.imageUris())
        for (id in listOf(0, 10)) {
            val scoped = Uri.parse("content://$id@example.documents/shared/42")
            val shared = share(scoped)
            assertEquals(listOf(scoped), parseSharedContent(shared)?.files)
            assertEquals(listOf(scoped), shared.clipData!!.imageUris())
            assertFalse(context.canReadSharedFile(scoped))
            assertNull(parseSharedContent(shared.apply { flags = 0 }))
        }
        assertTrue(ClipData.newPlainText("Text", "text").imageUris().isEmpty())
        assertNull(parseSharedContent(share(file).apply { flags = 0 }))
        assertNull(parseSharedContent(share(file).putExtra(Intent.EXTRA_STREAM, second)))
        for (uri in listOf("file:///local", "https://example.org", "content://dev.mmalt.attachments/1",
            "content://dev.mmalt.debug.attachments/1", "content://0@dev.mmalt.attachments/1",
            "content://10@dev.mmalt.TURBO.attachments/1", "content://0@dev.mmalt.debug.attachments/1",
            "content://10@%64ev.mmalt.attachments/1", "content://10%40example.documents/1",
            "content://10@0@example.documents/1", "content://user@example.documents/1",
            "content://-1@example.documents/1", "content://2147483648@example.documents/1",
            "content://%64ev.mmalt.attachments/1")) {
            val invalid = share(Uri.parse(uri))
            assertNull(parseSharedContent(invalid))
            assertTrue(invalid.clipData!!.imageUris().isEmpty())
        }
        val multiple = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            clipData = intent.clipData!!.also { it.addItem(ClipData.Item(second)) }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(file, second))
        }
        assertEquals(listOf(file, second), parseSharedContent(multiple)?.files)
        assertEquals(listOf(file, second), multiple.clipData!!.imageUris())
        repeat(MAX_ATTACHMENTS) { multiple.clipData!!.addItem(ClipData.Item(second)) }
        assertNull(parseSharedContent(multiple))
        assertTrue(multiple.clipData!!.imageUris().isEmpty())
    }

    @Test fun chooserAppendsTextOnlyAfterConfirmationAndDoesNotSendOrOverwrite() {
        val target = MessageTarget("c".repeat(26))
        val channel = ChatChannel(target.channelId, ChannelKind.Public, "Room", 1)
        val directory = Directory(listOf(channel), "me", 1)
        val cache = object : FeatureCache {
            override suspend fun read(key: String) = """{"text":"Prior draft"}"""
            override suspend fun write(key: String, data: String) {}
            override suspend fun remove(key: String) = error("Should not remove draft")
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No post expected") }, {})
        val client = OkHttpClient.Builder().addInterceptor { error("No HTTP expected") }.build()
        val transfer = AttachmentReader(scope, context, client, "synthetic") {}
        val inbox = SharedContentInbox()
        val draft = compose.runOnIdle { composer.open(target) }
        var opened: ChatChannel? = null
        try {
            inbox.receive(share(file))
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalComposer provides composer,
                        LocalSharedContent provides inbox, LocalAttachments provides transfer) {
                        SharedContentDialog(directory) { opened = it }
                    }
                }
            }
            val room = compose.onNodeWithTag("share-to-${channel.id}")
            val confirm = compose.onNodeWithTag("share-confirm")
            confirm.assertDoesNotExist()
            room.performClick()
            compose.waitUntil(5000) { !draft.value.loading }
            confirm.assertIsEnabled().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("Could not add to the draft", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(opened)
            assertTrue(transfer.pending.value.isEmpty())
            compose.runOnIdle {
                inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Shared note"))
            }
            confirm.assertDoesNotExist()
            room.performClick()
            confirm.assertIsEnabled()
            assertNull(opened)
            assertEquals("Prior draft", draft.value.text)
            confirm.performClick()
            compose.waitUntil(5000) { draft.value.text == "Prior draft\nShared note" }
            compose.runOnIdle {
                assertEquals(channel, opened)
                assertNull(inbox.pending)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun selfIsFirstAndCanReceiveSharedTextWithoutAnExistingChat() = shareToPerson(selfChat = true)

    @Test fun searchFindsPeopleWithoutAChatAndRejectsWrongDestination() = shareToPerson(selfChat = false)

    private fun shareToPerson(selfChat: Boolean) {
        val self = "m".repeat(26)
        val peer = if (selfChat) self else "a".repeat(26)
        val room = ChatChannel("r".repeat(26), ChannelKind.Public, "Room", 10)
        val dm = "d".repeat(26)
        val target = MessageTarget(dm)
        val destination = if (selfChat) ChatChannel(dm, ChannelKind.Direct, "", 5, generatedTitle = GeneratedTitle.Self)
            else ChatChannel(dm, ChannelKind.Direct, "Alex", 5, peerId = peer)
        val directory = mutableStateOf(Directory(listOf(room), self, 1, username = "tester"))
        val created = CopyOnWriteArrayList<String>()
        val api = AccountApi("fake") { request ->
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            when (request.url.encodedPath.removePrefix("/api/v4")) {
                "/users/search" -> {
                    assertFalse(selfChat)
                    assertEquals("alex", JSONObject(body).getString("term"))
                    """[{"id":"$peer","username":"alex","first_name":"Alex"}]"""
                }
                "/channels/direct" -> {
                    created += body
                    """{"id":"$dm","type":"D","name":"${self}__$peer"}"""
                }
                else -> error("Unexpected account request")
            }
        }
        val writes = CopyOnWriteArrayList<String>()
        val cache = object : FeatureCache {
            override suspend fun read(key: String): String? = null
            override suspend fun write(key: String, data: String) {
                assertEquals(target.key, key)
                writes += JSONObject(data).getString("text")
            }
            override suspend fun remove(key: String) = error("No draft removals expected")
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val people = PeopleReader(scope, api, TypingSender(), {})
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpected upload") }.build()
        val transfer = AttachmentReader(scope, context, client, "fake") {}
        val inbox = SharedContentInbox()
        var opened: ChatChannel? = null
        var attempts = 0
        try {
            inbox.receive(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "Shared note"))
            compose.setContent {
                val current = directory.value
                SideEffect { people.update(current, null) }
                MaterialTheme {
                    CompositionLocalProvider(LocalPeople provides people, LocalStrings provides UiStrings.English,
                        LocalComposer provides composer, LocalSharedContent provides inbox, LocalAttachments provides transfer) {
                        SharedContentDialog(current, resolve = { id ->
                            assertEquals(dm, id)
                            attempts++
                            if (!selfChat && attempts == 1) destination.copy(peerId = "x".repeat(26))
                            else {
                                directory.value = current.copy(channels = listOf(room, destination))
                                destination
                            }
                        }) { opened = it }
                    }
                }
            }
            val first = compose.onNodeWithTag("share-to-user-$self").assertIsDisplayed().assertTextContains("You")
            val roomRow = compose.onNodeWithTag("share-to-${room.id}")
            assertTrue(first.fetchSemanticsNode().boundsInRoot.bottom <= roomRow.fetchSemanticsNode().boundsInRoot.top)
            val tag = "share-to-user-$peer"
            val confirm = compose.onNodeWithTag("share-confirm")
            if (!selfChat) {
                compose.onNodeWithTag("share-query").performTextInput("@alex")
                compose.waitUntil(5000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                first.assertDoesNotExist()
            }
            assertTrue(created.isEmpty())
            confirm.assertDoesNotExist()
            val person = compose.onNodeWithTag(tag).assertIsDisplayed()
            person.performClick()
            if (!selfChat) {
                compose.waitUntil(5000) {
                    compose.onAllNodesWithText("Could not open chat.", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                confirm.assertDoesNotExist()
                assertTrue(writes.isEmpty())
                person.performClick()
            }
            compose.waitUntil(5000) {
                compose.onAllNodes(hasTestTag("share-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(JSONArray(listOf(self, peer)).toString(), created.single())
            val draft = compose.runOnIdle { composer.open(target) }
            assertTrue(draft.value.text.isEmpty())
            assertTrue(writes.isEmpty())
            assertNull(opened)
            assertTrue(transfer.pending.value.isEmpty())
            confirm.performClick()
            compose.waitUntil(5000) { writes.isNotEmpty() }
            compose.runOnIdle {
                assertEquals(destination, opened)
                assertEquals("Shared note", draft.value.text)
                assertNull(draft.value.pendingId)
                assertEquals(listOf("Shared note"), writes.toList())
                assertNull(inbox.pending)
            }
        } finally {
            scope.cancel()
        }
    }
}

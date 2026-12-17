package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class MessageInputTest {
    @get:Rule val compose = createComposeRule()

    @Test fun offlineQueueShowsInlineAndAllowsOpeningOnlyTheChosenPost() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "queue-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val channel = ChatChannel("c".repeat(26), ChannelKind.Direct, "Test", 100)
        val target = MessageTarget(channel.id)
        val cache = RoomChatCache(db)
        val composer = MessageComposer(parent, cache, MessageSender { _, _, _ -> error("Offline") }, {})
        val queue = checkNotNull(composer.outbox)
        try {
            cache.replaceDirectory(Directory(listOf(channel), "me", 1))
            compose.runOnIdle { queue.directory(setOf(channel.id), online = false) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        Column {
                            Box(Modifier.weight(1f)) {
                                ChatTimeline(ChatState(selected = channel), {}, {}, {}, {}, {}, {}, null, null)
                            }
                            OutgoingStatus(target, queue)
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                queue.enqueue(Outgoing("first", target, "One", emptyList(), 1))
                queue.enqueue(Outgoing("other", target.copy(rootId = "r".repeat(26)), "Reply", emptyList(), 2))
                queue.enqueue(Outgoing("second", target, "Two", emptyList(), 3))
            }
            compose.onNodeWithTag("pending-first").assertTextContains("One").assertIsDisplayed()
            compose.onNodeWithTag("pending-second").assertTextContains("Two").assertIsDisplayed()
            compose.onNodeWithTag("pending-other").assertDoesNotExist()
            compose.onNodeWithTag("outgoing").assertTextContains("В очереди · 2").performClick()
            compose.onNodeWithTag("queue-first").assertIsDisplayed()
            compose.onNodeWithTag("queue-other").assertDoesNotExist()
            compose.onNodeWithTag("queue-second").performClick()
            compose.onNodeWithText("Убрать из очереди").performClick()
            compose.waitUntil(5000) { queue.items.value.size == 2 }
            assertEquals(listOf("first", "other"), queue.items.value.map { it.id })
            compose.onNodeWithTag("queue-second").assertDoesNotExist()
        } finally {
            parent.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun sentPostIsRevealedOnlyAfterItArrivesInTheOpenConversation() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "sent-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val channel = ChatChannel("room", ChannelKind.Direct, "Тест", 100)
        val target = MessageTarget(channel.id)
        val cache = RoomChatCache(db)
        val composer = MessageComposer(parent, cache, MessageSender { _, _, _ -> "sent-post" }, {})
        val old = (80 downTo 1).map { ChatPost("p$it", channel.id, "peer", "Пост $it", it.toLong()) }
        var page by mutableStateOf(Timeline(old, 100))
        try {
            cache.replaceDirectory(Directory(listOf(channel), "me", 1))
            val queue = checkNotNull(composer.outbox)
            compose.runOnIdle { queue.directory(setOf(channel.id), online = true) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        ChatTimeline(ChatState(selected = channel, timeline = page), {}, {}, {}, {}, {}, {}, null, null)
                    }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.onNodeWithTag("timeline").performScrollToIndex(32)
            compose.runOnIdle {
                composer.edit(target, "Отправлено")
                composer.send(target)
            }
            compose.waitUntil(5000) { draft.value.text.isEmpty() && queue.items.value.isEmpty() }
            compose.runOnIdle {
                page = Timeline(listOf(ChatPost("different", channel.id, "peer", "Другой пост", 81)) + old, 101)
            }
            compose.onNodeWithTag("post-p46").assertIsDisplayed()
            compose.runOnIdle {
                page = Timeline(listOf(ChatPost("sent-post", channel.id, "me", "Отправлено", 82)) + page.posts, 102)
            }
            compose.onNodeWithTag("post-sent-post").assertIsDisplayed()
        } finally {
            parent.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun switchingToAThreadRetainsTheRoomDraftAndRetryRequiresConfirmation() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "drafts-${UUID.randomUUID()}.db"
        val db = ChatDatabase.open(context, name)
        val cache = RoomChatCache(db)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        val room = MessageTarget("c".repeat(26))
        val thread = room.copy(rootId = "r".repeat(26))
        val calls = CopyOnWriteArrayList<Pair<MessageTarget, String>>()
        val sender = MessageSender { destination, text, _ ->
            calls += destination to text
            if (calls.size == 1) throw IOException("Lost response")
            "p".repeat(26)
        }
        val composer = MessageComposer(parent, cache, sender, {})
        var target by mutableStateOf(room)
        val input = compose.onNodeWithTag("message-input")
        val send = compose.onNodeWithTag("send-message")
        try {
            cache.replaceDirectory(Directory(listOf(ChatChannel(room.channelId, ChannelKind.Public, "Команда", 1)), "me", 1))
            val queue = checkNotNull(composer.outbox)
            compose.runOnIdle { queue.directory(setOf(room.channelId), online = true) }
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalComposer provides composer) {
                        MessageInput(target.channelId, target.rootId)
                    }
                }
            }
            val channelDraft = compose.runOnIdle { composer.open(room) }
            compose.waitUntil(5000) { !channelDraft.value.loading }
            send.assertIsNotEnabled()
            input.performTextInput("Неотправленный текст")
            val threadDraft = compose.runOnIdle { target = thread; composer.open(thread) }
            compose.waitUntil(5000) { !threadDraft.value.loading }
            send.assertIsNotEnabled()
            input.performTextInput("Мой ответ")
            compose.onNodeWithTag("message-emoji").performClick()
            compose.onNodeWithTag("quick-fire").performClick()
            val reply = "Мой ответ🔥"
            input.assertTextContains(reply)
            send.performClick()
            input.assertIsNotFocused()
            compose.waitUntil(5000) { queue.items.value.singleOrNull()?.delivery == Delivery.Unconfirmed }
            assertEquals("", threadDraft.value.text)
            send.assertIsNotEnabled()
            val pending = compose.onNodeWithTag("outgoing")
            val retry = compose.onNodeWithText(UiStrings.Russian.retry)
            pending.assertTextContains(reply).performClick()
            retry.performClick()
            compose.onNodeWithText(UiStrings.Russian.duplicateWarning).assertIsDisplayed()
            compose.onNodeWithText(UiStrings.Russian.close).performClick()
            compose.runOnIdle { assertEquals(listOf(thread to reply), calls.toList()) }
            pending.performClick()
            retry.performClick()
            retry.performClick()
            input.assertIsNotFocused()
            compose.waitUntil(5000) { queue.items.value.isEmpty() }
            send.assertIsNotEnabled()
            compose.runOnIdle { target = room }
            input.assertTextContains("Неотправленный текст").assertIsDisplayed()
            assertEquals(listOf(thread to reply, thread to reply), calls.toList())
            compose.waitUntil(5000) {
                runBlocking { cache.read(thread.key) == null && cache.read(room.key) != null }
            }
            cache.removeChannel(room.channelId)
            assertNull(cache.read(room.key))
        } finally {
            parent.coroutineContext[Job]!!.cancelAndJoin()
            db.close()
            context.deleteDatabase(name)
        }
    }
}

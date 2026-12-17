package dev.mmalt

import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class OfflineReaderTest {
    @get:Rule val compose = createComposeRule()

    private val now = 1_700_000_000_000L
    private val directory = Directory(List(120) {
        ChatChannel("c$it", ChannelKind.Public, "Канал $it", now - it)
    }, "me", now)

    private fun history(id: String) = List(60) {
        ChatPost("$id-$it", id, "me", "Кеш $id / $it", now - it * 1000)
    }

    @Test fun cachedReaderWorksWhileRequestsAreBlockedThenOffline() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "offline-reader-${UUID.randomUUID()}.db"
        val seed = ChatDatabase.open(context, name)
        val parent = CoroutineScope(Dispatchers.Main.immediate)
        try {
            try {
                val cache = RoomChatCache(seed)
                cache.replaceDirectory(directory)
                for (id in listOf("c0", "c1")) cache.savePage(id, PostPage(history(id), null), null, now)
            } finally {
                seed.close()
            }
            val db = ChatDatabase.open(context, name)
            val source = BlockedSource()
            val reader = ChatController(parent, source, RoomChatCache(db), expired = { error("Unexpected logout") })
            try {
                compose.setContent {
                    ChatScreen(reader.state.collectAsState().value, reader::open, reader::back,
                        reader::refresh, reader::loadOlder, {})
                }
                val start = elapsedRealtime()
                compose.runOnIdle { reader.resume() }
                compose.waitUntil(timeoutMillis = 10_000) { source.directoryStarted.isCompleted }
                compose.onNodeWithTag("channel-c0").assertIsDisplayed()
                val listMs = elapsedRealtime() - start
                compose.onNodeWithTag("section-Public").performClick()
                compose.onNodeWithTag("channel-c0").assertDoesNotExist()
                compose.onNodeWithTag("section-Public").performClick()

                fun open(id: String): Long {
                    val tap = elapsedRealtime()
                    compose.onNodeWithTag("channel-$id").performClick()
                    compose.waitUntil(timeoutMillis = 10_000) { source.started.getValue(id).isCompleted }
                    compose.onNodeWithText("Кеш $id / 0").assertIsDisplayed()
                    return elapsedRealtime() - tap
                }

                val firstMs = open("c0")
                compose.onNodeWithTag("chat-back").performClick()
                val secondMs = open("c1")
                compose.onNodeWithText("Кеш c0 / 0").assertDoesNotExist()
                compose.onNodeWithTag("sync-status").assertTextContains("Обновляем", substring = true)
                assertTrue(reader.state.value.timeline.posts.all { it.channelId == "c1" })
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("stream", "Synthetic UI test including harness, ms: list=$listMs first=$firstMs second=$secondMs\n")
                })

                source.fail.complete(Unit)
                compose.waitUntil(timeoutMillis = 10_000) {
                    val state = reader.state.value
                    state.timelineSync.issue == SyncIssue.Offline && state.directorySync.issue == SyncIssue.Offline
                }
                compose.onNodeWithTag("sync-status").assertTextContains("Нет сети", substring = true)
                compose.onNodeWithText("Кеш c1 / 0").assertIsDisplayed()
                source.online.set(true)
                compose.onNodeWithTag("refresh").performClick()
                compose.waitUntil(timeoutMillis = 10_000) {
                    reader.state.value.timeline.posts.firstOrNull()?.text == "Обновлено c1"
                }
                compose.onNodeWithText("Обновлено c1").assertIsDisplayed()
                compose.onNodeWithText("Кеш c0 / 0").assertDoesNotExist()
            } finally {
                withContext(Dispatchers.Main.immediate) { reader.stop() }
                db.close()
            }
        } finally {
            parent.cancel()
            context.deleteDatabase(name)
        }
    }

    private inner class BlockedSource : ChatSource {
        val directoryStarted = CompletableDeferred<Unit>()
        val started = listOf("c0", "c1").associateWith { CompletableDeferred<Unit>() }
        val fail = CompletableDeferred<Unit>()
        val online = AtomicBoolean()

        override suspend fun directory(): Directory {
            directoryStarted.complete(Unit)
            fail.await()
            throw IOException("Offline")
        }

        override suspend fun posts(channelId: String, before: String?): PostPage {
            started.getValue(channelId).complete(Unit)
            fail.await()
            if (!online.get()) throw IOException("Offline")
            val page = history(channelId).take(50).toMutableList()
            page[0] = page.first().copy(text = "Обновлено $channelId")
            return PostPage(page, page.last().id)
        }

        override suspend fun names(userIds: List<String>) = emptyMap<String, String>()
    }
}

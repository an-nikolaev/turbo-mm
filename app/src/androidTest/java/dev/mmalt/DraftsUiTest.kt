package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DraftsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun localDraftsOpenWhileScheduleIsSlowAndBothCountsFollowTheirOwnRows() {
        val channel = MessageTarget("c".repeat(26))
        val thread = channel.copy(rootId = "r".repeat(26))
        val me = "u".repeat(26)
        val team = "t".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel.channelId, ChannelKind.Public, "Room", 1, teamId = team)), me)
        val saved = mapOf(channel.key to """{"text":"A message"}""", thread.key to """{"text":"A reply"}""")
        val cache = object : FeatureCache {
            override suspend fun draftKeys() = saved.keys.toList()
            override suspend fun read(key: String) = saved[key]
            override suspend fun write(key: String, data: String) = error("Unexpected write")
            override suspend fun remove(key: String) = error("Unexpected removal")
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val response = CompletableDeferred<String>()
        val reader = ScheduledReader(scope, ScheduledApi("fake") { request ->
            assertEquals("GET", request.method)
            response.await()
        }, {})
        reader.updateDirectory(directory)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Unexpected send") }, {})
        val scheduled = mutableStateOf(false)
        var target: MessageTarget? = null
        lateinit var drafts: DraftsState
        try {
            compose.setContent {
                CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalComposer provides composer,
                    LocalScheduled provides reader) {
                    drafts = rememberDrafts(directory)
                    DraftsScreen(drafts, directory, scheduled.value, { scheduled.value = it }, {}, { target = it })
                }
            }
            compose.waitUntil(5000) { !composer.drafts.value.loading && reader.state.value.loading }
            compose.onNodeWithTag("drafts-unsent").assertIsSelected().assertTextContains("2")
            compose.onNodeWithTag("drafts-scheduled").assertTextContains("…")
            compose.onNodeWithText("A reply").performClick()
            compose.runOnIdle {
                assertEquals(thread, target)
                assertEquals(2, drafts.count)
            }
            compose.onNodeWithText("A message").performClick()
            compose.runOnIdle { assertEquals(channel, target) }
            val post = JSONObject().put("user_id", me).put("id", "p".repeat(26)).put("channel_id", channel.channelId)
                .put("message", "Later").put("create_at", 1).put("scheduled_at", System.currentTimeMillis() + 3600_000L)
            response.complete(JSONObject().put(team, JSONArray().put(post)).put("directChannels", JSONArray()).toString())
            compose.waitUntil(5000) { reader.state.value.posts.size == 1 }
            compose.onNodeWithTag("drafts-scheduled").assertTextContains("1").performClick()
            compose.onNodeWithText("Later").assertIsDisplayed()
            compose.runOnIdle { assertEquals(3, drafts.count) }
            compose.onNodeWithTag("drafts-unsent").performClick()
            compose.onNodeWithText("A reply").assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }
}

package dev.mmalt

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ScheduledUiTest {
    @get:Rule val compose = createComposeRule()
    private val channel = "c".repeat(26)
    private val root = "r".repeat(26)
    private val team = "t".repeat(26)
    private val me = "u".repeat(26)
    private val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Synthetic", 1, teamId = team)), me)
    private val cache = object : FeatureCache {
        override suspend fun read(key: String): String? = null
        override suspend fun write(key: String, data: String) {}
        override suspend fun remove(key: String) {}
    }

    @Test fun longPressChoosesAPresetForAReplyWithoutAnImmediatePost() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("schedule-presets", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val requests = CopyOnWriteArrayList<JSONObject>()
        val api = ScheduledApi("fake") { request ->
            val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            requests += body
            body.put("user_id", me).toString()
        }
        val scheduled = ScheduledReader(scope, api, {})
        scheduled.updateDirectory(directory)
        val composer = MessageComposer(scope, cache, MessageSender { _, _, _ -> error("No immediate send expected") }, {})
        val target = MessageTarget(channel, root)
        try {
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalStrings provides UiStrings.English, LocalComposer provides composer,
                        LocalScheduled provides scheduled) { MessageInput(channel, root) }
                }
            }
            val draft = compose.runOnIdle { composer.open(target) }
            compose.waitUntil(5000) { !draft.value.loading }
            compose.onNodeWithTag("message-input").performTextInput("Deferred")
            compose.onNodeWithTag("send-message").performTouchInput { longClick() }
            compose.onNodeWithText("Tomorrow at 09:00").assertIsDisplayed()
            compose.onNodeWithText("Next Monday at 09:00").assertIsDisplayed()
            compose.onNodeWithText("Custom date and time…").assertIsDisplayed()
            compose.onNodeWithTag("schedule-settings").performClick()
            compose.onNodeWithTag("preset-day-1").performClick()
            compose.onNodeWithTag("preset-option-5").performClick()
            compose.onNodeWithTag("presets-save").performClick()
            compose.onNodeWithText("Next Friday at 09:00").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            compose.onNodeWithTag("schedule-preset-1").performClick()
            compose.waitUntil(5000) { draft.value.text.isEmpty() }
            val body = requests.single()
            assertEquals(root, body.getString("root_id"))
            assertEquals("Deferred", body.getString("message"))
            assertTrue(body.getLong("scheduled_at") > System.currentTimeMillis())
            compose.onNodeWithTag("send-message").assertIsNotEnabled()
        } finally {
            scope.cancel()
            prefs.edit().clear().apply()
        }
    }

    @Test fun listEditsThenCancelsOneScheduledMessageAfterConfirmation() {
        val id = "p".repeat(26)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val calls = CopyOnWriteArrayList<String>()
        val original = JSONObject().put("id", id).put("user_id", me).put("channel_id", channel)
            .put("create_at", 1L).put("message", "Original")
            .put("scheduled_at", System.currentTimeMillis() + 3600_000L)
        val api = ScheduledApi("fake") { request ->
            calls += request.method
            when (request.method) {
                "GET" -> JSONObject().put(team, JSONArray().put(original)).put("directChannels", JSONArray()).toString()
                "PUT" -> Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                "DELETE" -> original.toString()
                else -> error("Unexpected request")
            }
        }
        val reader = ScheduledReader(scope, api, {})
        reader.updateDirectory(directory)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalScheduled provides reader) {
                    DraftsScreen(rememberDrafts(directory), directory, scheduledTab = true,
                        onTab = {}, onBack = {}, onOpen = {})
                }
            }
            compose.waitUntil(5000) { reader.state.value.posts.isNotEmpty() }
            compose.onNodeWithTag("drafts-scheduled").assertIsSelected().assertTextContains("1")
            val item = compose.onNodeWithTag("scheduled-$id")
            item.performClick()
            compose.onNodeWithTag("scheduled-edit").performClick()
            compose.onNodeWithTag("scheduled-text").performTextReplacement("Updated")
            compose.onNodeWithTag("scheduled-confirm").performClick()
            compose.waitUntil(5000) { reader.state.value.posts.singleOrNull()?.message == "Updated" }
            item.assertTextContains("Updated").performClick()
            compose.onNodeWithTag("scheduled-delete").performClick()
            assertEquals(listOf("GET", "PUT"), calls.toList())
            compose.onNodeWithTag("scheduled-confirm").performClick()
            compose.waitUntil(5000) { reader.state.value.posts.isEmpty() }
            item.assertDoesNotExist()
            compose.onNodeWithTag("drafts-scheduled").assertTextContains("0")
            assertEquals(listOf("GET", "PUT", "DELETE"), calls.toList())
        } finally {
            scope.cancel()
        }
    }
}

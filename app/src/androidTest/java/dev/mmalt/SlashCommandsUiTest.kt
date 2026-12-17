package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SlashCommandsUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun suggestionOnlyInsertsAndSendShowsPrivateReply() {
        val calls = CopyOnWriteArrayList<String>()
        val api = AccountApi("test") { request ->
            calls += request.method
            if (request.method == "GET")
                """[{"trigger":"example","auto_complete_hint":"[name]","auto_complete_desc":"Demo"}]"""
            else """{"response_type":"ephemeral","text":"Private result"}"""
        }
        val cache = object : FeatureCache {
            private var stored: String? = null
            override suspend fun read(key: String) = stored
            override suspend fun write(key: String, data: String) { stored = data }
            override suspend fun remove(key: String) { stored = null }
        }
        val target = MessageTarget("c".repeat(26), "r".repeat(26))
        lateinit var composer: MessageComposer
        compose.setContent {
            val scope = rememberCoroutineScope()
            composer = remember {
                MessageComposer(scope, cache, MessageSender { _, _, _ -> error("Post") }, {},
                    commands = SlashCommands(api, {}) { "t".repeat(26) })
            }
            MaterialTheme {
                CompositionLocalProvider(LocalComposer provides composer) {
                    MessageInput(target.channelId, target.rootId)
                }
            }
        }
        val draft = compose.runOnIdle { composer.open(target) }
        compose.waitUntil(5000) { !draft.value.loading }
        val field = compose.onNodeWithTag("message-input")
        field.performClick().performTextInput("/ex")
        compose.waitUntil(5000) { compose.onAllNodesWithTag("slash-example").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("slash-example").assertTextContains("[name]").assertTextContains("Demo").performClick()
        field.assertTextContains("/example ")
        assertEquals(listOf("GET"), calls.toList())
        field.performTextInput("Name")
        compose.onNodeWithTag("send-message").performClick()
        compose.waitUntil(5000) { draft.value.text.isEmpty() }
        assertEquals(listOf("GET", "POST"), calls.toList())
        compose.onNodeWithTag("command-reply").assertTextContains("Private result").performClick()
        compose.onNodeWithText("Готово").assertIsDisplayed().performClick()
        compose.onNodeWithTag("dismiss-command-reply").performClick()
        compose.onNodeWithTag("command-reply").assertDoesNotExist()
    }
}

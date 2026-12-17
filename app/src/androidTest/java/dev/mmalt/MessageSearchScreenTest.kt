package dev.mmalt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class MessageSearchScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun submitRetryOpenReplyAndReturnToResultsWithoutResubmitting() {
        val channel = "c".repeat(26)
        val root = "r".repeat(26)
        val post = "p".repeat(26)
        val user = "u".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Test", 1)), user)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val calls = AtomicInteger()
        val api = MattermostSearch("fake") {
            if (calls.incrementAndGet() == 1) throw IOException()
            """{"order":["$post"],"posts":{"$post":{
                "channel_id":"$channel","root_id":"$root","id":"$post","create_at":4,
                "user_id":"$user","message":"Synthetic result"}}}"""
        }
        val reader = MessageSearch(scope, api, {})
        var open by mutableStateOf(true)
        var target: ChatPost? = null
        try {
            reader.updateDirectory(directory)
            compose.setContent {
                if (open) MessageSearchScreen(reader, directory, onBack = { open = false },
                    onOpen = { target = it; open = false })
            }
            val field = compose.onNodeWithTag("search-query")
            compose.onNodeWithTag("search-submit").assertIsNotEnabled()
            field.performTextInput("Synthetic")
            assertEquals(0, calls.get())
            field.performImeAction()
            compose.waitUntil(5000) { reader.state.value.issue == SearchIssue.Offline }
            compose.onNodeWithTag("search-retry").performClick()
            compose.waitUntil(5000) { reader.state.value.posts.isNotEmpty() }
            val result = compose.onNodeWithTag("search-result-$post")
            result.assertTextContains("Synthetic result").performClick()
            compose.runOnIdle {
                assertEquals(post, target?.id)
                assertEquals(root, target?.rootId)
                open = true
            }
            result.assertIsDisplayed()
            field.assertTextContains("Synthetic")
            assertEquals(2, calls.get())
            compose.onNodeWithTag("search-back").performClick()
            compose.runOnIdle {
                assertTrue(!open)
                assertEquals(MessageSearchState(), reader.state.value)
            }
        } finally {
            scope.cancel()
        }
    }
}

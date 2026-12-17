package dev.mmalt

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class BookmarkScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun saveReplyFromMenuOpenByReplyIdAndRemoveFromList() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val saved = AtomicBoolean()
        val me = "m".repeat(26)
        val channel = "c".repeat(26)
        val id = "p".repeat(26)
        val root = "r".repeat(26)
        val post = ChatPost(id, channel, me, "Synthetic reply", 123, reply = true, rootId = root)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Public, "Тест", 1)), me)
        val api = MattermostBookmarks("fake") { req ->
            when {
                req.method != "GET" -> {
                    saved.set(req.method == "PUT")
                    """{"status":"OK"}"""
                }
                req.url.pathSegments.last() == "flagged_post" ->
                    if (saved.get()) """[{"category":"flagged_post","name":"$id","user_id":"$me"}]""" else "[]"
                saved.get() -> """{"order":["$id"],"posts":{"$id":{
                    "id":"$id","root_id":"$root","channel_id":"$channel","user_id":"$me",
                    "create_at":123,"message":"Synthetic reply"}}}"""
                else -> """{"order":[],"posts":{}}"""
            }
        }
        val reader = BookmarkReader(scope, api, {})
        var opened: ChatPost? = null
        var showList by mutableStateOf(false)
        try {
            compose.setContent {
                if (showList) {
                    BookmarkScreen(reader, directory, onBack = { showList = false }, onOpen = { opened = it })
                } else MaterialTheme {
                    CompositionLocalProvider(LocalBookmarks provides reader) {
                        BookmarkMenuItem(post) { showList = true }
                    }
                }
            }
            compose.runOnIdle { reader.updateDirectory(directory) }
            compose.waitUntil(5000) { reader.state.value.ids != null }
            compose.onNodeWithTag("message-bookmark").assertTextContains("Добавить в закладки").performClick()
            compose.waitUntil(5000) { reader.state.value.fetchedAt > 0L }
            compose.onNodeWithText("Synthetic reply").assertIsDisplayed()
            compose.onNodeWithTag("bookmark-$id").performClick()
            compose.runOnIdle {
                assertEquals(post, opened)
                reader.updateText(channel, id, "Updated reply")
            }
            compose.onNodeWithText("Updated reply").assertIsDisplayed()
            compose.onNodeWithTag("remove-bookmark-$id").performClick()
            compose.waitUntil(5000) { reader.state.value.ids?.isEmpty() == true }
            compose.onNodeWithText("Здесь появятся сообщения, добавленные в закладки").assertIsDisplayed()
            compose.onNodeWithTag("bookmarks-back").performClick()
            compose.onNodeWithTag("message-bookmark").assertTextContains("Добавить в закладки")
        } finally {
            scope.cancel()
        }
    }
}

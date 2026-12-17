package dev.mmalt

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ThreadFollowUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun actionUpdatesBadgeAndCachedPostWithoutReloadingTheChannel() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val cache = RoomChatCache(db)
        val room = ChatChannel("c".repeat(26), ChannelKind.Public, "Chat", 1, teamId = "t".repeat(26))
        val directory = Directory(listOf(room), "u".repeat(26), 1)
        val post = ChatPost("p".repeat(26), room.id, directory.selfId, "Synthetic", 1, replyCount = 4, following = true)
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val reader = ThreadReader(scope, ChatHttp { _, _ -> error("Unexpected read") }, cache, {},
            following = MattermostFollowing("fake") { request ->
                assertEquals("DELETE", request.method)
                """{"status":"OK"}"""
            })
        try {
            cache.replaceDirectory(directory)
            cache.savePage(room.id, PostPage(listOf(post), null), null, 2)
            reader.updateDirectory(directory)
            compose.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalThreadReader provides reader) {
                        Column {
                            ThreadFollowBadge(post)
                            ThreadFollowAction(post) {}
                        }
                    }
                }
            }
            val badge = compose.onNodeWithTag("thread-following-${post.id}")
            val action = compose.onNodeWithTag("thread-follow")
            badge.assertIsDisplayed()
            action.assertTextContains("Отписаться от треда").performClick()
            compose.waitUntil(5000) { reader.follows.value[post.id] == ThreadFollow(false) }
            badge.assertDoesNotExist()
            action.assertTextContains("Подписаться на тред")
            withTimeout(5000) {
                while (cache.cachedPost(post.id)?.following != false) delay(10)
            }
            cache.updateText("other", post.id, "Wrong channel")
            assertEquals(post.copy(following = false), cache.cachedPost(post.id))
            cache.updateText(room.id, post.id, "Edited")
            assertEquals(post.copy(following = false, text = "Edited", edited = true), cache.cachedPost(post.id))
        } finally {
            scope.cancel()
            db.close()
        }
    }
}

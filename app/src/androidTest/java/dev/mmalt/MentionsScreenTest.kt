package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MentionsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun localFiltersKeepEachPositionAndLetEmptyResultsLoadMore() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val self = "u".repeat(26)
        val here = "h".repeat(26)
        val other = "o".repeat(26)
        val direct = "d".repeat(26)
        val group = "g".repeat(26)
        val directory = Directory(listOf(
            ChatChannel(here, ChannelKind.Public, "Here", 1, teamId = "team"),
            ChatChannel(other, ChannelKind.Public, "Other", 1, teamId = "elsewhere"),
            ChatChannel(direct, ChannelKind.Direct, "Personal", 1),
            ChatChannel(group, ChannelKind.Group, "Group", 1),
        ), self, username = "alex")
        fun id(i: Int) = i.toString().padStart(26, 'p')
        fun page(more: Boolean): String {
            val order = JSONArray()
            val posts = JSONObject()
            val rooms = if (more) listOf(direct, group) else List(24) { other } + here
            for ((index, room) in rooms.withIndex()) {
                val key = id(if (more) 25 + index else index)
                order.put(key)
                posts.put(key, JSONObject().put("id", key).put("channel_id", room).put("user_id", self)
                    .put("message", if (room == here) "urgent" else "@Alex").put("create_at", 100 - index))
            }
            return JSONObject().put("order", order).put("posts", posts).toString()
        }
        val calls = AtomicInteger()
        val reader = MentionsReader(scope, AccountApi("fake") {
            """{"id":"$self","username":"alex","notify_props":{"mention_keys":"urgent"}}"""
        }, {}, MattermostSearch("fake") { page(calls.incrementAndGet() == 2) })
        var visible by mutableStateOf(true)
        try {
            compose.setContent {
                val tabs = rememberSaveableStateHolder()
                CompositionLocalProvider(LocalStrings provides UiStrings.English) {
                    if (visible) tabs.SaveableStateProvider("mentions") {
                        MentionsScreen(reader, directory, {}, "team") { _, _, _ -> visible = false }
                    }
                }
            }
            compose.waitUntil(5000) { reader.state.value.hits.size == 25 }
            val workspace = compose.onNodeWithTag("mentions-workspace")
            val only = compose.onNodeWithTag("mentions-direct")
            val anchor = compose.onNodeWithTag("mention-${id(13)}")
            compose.onNodeWithTag("mentions-list").performScrollToIndex(13)
            workspace.assertTextContains("All workspaces").performClick()
            compose.onNodeWithTag("mention-${id(24)}").assertIsDisplayed()
            only.assertTextContains("Only @alex").performClick()
            compose.onNodeWithTag("mentions-no-matches").assertIsDisplayed()
            assertEquals(1, calls.get())
            compose.onNodeWithTag("mentions-more").performClick()
            compose.waitUntil(5000) { reader.state.value.hits.size == 27 }
            compose.onNodeWithTag("mention-${id(26)}").assertIsDisplayed()
            val dm = compose.onNodeWithTag("mention-${id(25)}")
            dm.assertIsDisplayed().performClick()
            dm.assertDoesNotExist()
            compose.runOnIdle { visible = true }
            dm.assertIsDisplayed()
            compose.onNodeWithTag("mention-${id(24)}").assertDoesNotExist()
            workspace.assertTextContains("Current workspace").performClick()
            only.performClick()
            anchor.assertIsDisplayed()
            assertEquals(2, calls.get())
            compose.onNodeWithTag("mentions-refresh").performClick()
            compose.waitUntil(5000) { calls.get() == 3 && !reader.state.value.sync.refreshing }
            anchor.assertIsDisplayed()
        } finally {
            scope.cancel()
        }
    }

    @Test fun openReplyReturnAndRefreshWithoutReissuingOnBack() {
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        val self = "u".repeat(26)
        val channel = "c".repeat(26)
        val root = "r".repeat(26)
        val post = "p".repeat(26)
        val directory = Directory(listOf(ChatChannel(channel, ChannelKind.Private, "Example", 1)), self)
        val calls = AtomicInteger()
        val reader = MentionsReader(scope, AccountApi("fake") { """{"id":"$self","username":"alex"}""" }, {},
            MattermostSearch("fake") {
                calls.incrementAndGet()
                """{"order":["$post"],"posts":{"$post":{"id":"$post","channel_id":"$channel","root_id":"$root",
                    "user_id":"$self","message":"Hello @alex","create_at":3}}}"""
            })
        var open by mutableStateOf(true)
        var target: ChatPost? = null
        try {
            compose.setContent {
                if (open) MentionsScreen(reader, directory, { open = false }) { row, _, _ ->
                    target = row
                    open = false
                }
            }
            compose.waitUntil(5000) { reader.state.value.hits.isNotEmpty() }
            val row = compose.onNodeWithTag("mention-$post")
            row.assertTextContains("Hello @alex").performClick()
            compose.runOnIdle {
                assertEquals(root, target?.rootId)
                open = true
            }
            row.assertIsDisplayed()
            assertEquals(1, calls.get())
            compose.onNodeWithTag("mentions-refresh").performClick()
            compose.waitUntil(5000) { calls.get() == 2 && !reader.state.value.sync.refreshing }
            compose.onNodeWithTag("mentions-back").performClick()
            row.assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }
}

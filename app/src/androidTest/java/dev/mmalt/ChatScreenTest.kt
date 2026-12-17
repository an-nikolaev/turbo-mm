package dev.mmalt

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatScreenTest {
    @get:Rule val compose = createComposeRule()

    private val savedAt = 1_700_000_000_000L
    private val channel = ChatChannel("room", ChannelKind.Public, "Общий канал", savedAt)
    private val direct = ChatChannel("dm", ChannelKind.Direct, "Личный чат", savedAt, peerId = "peer")
    private val directory = Directory(listOf(channel, direct), "me", savedAt, mapOf("peer" to "Ирина Тестова"))
    private val latest = ChatPost("recent", "dm", "peer", "Последнее сообщение", savedAt)
    private val offline = SyncState(issue = SyncIssue.Offline)

    @Test fun localFilterAndSectionsRemainUsableDuringRefresh() {
        compose.setContent {
            ChatScreen(ChatState(directory = directory), {}, {}, {}, {}, {})
        }
        compose.onNodeWithTag("sync-status").assertTextContains("Обновляем", substring = true)
        compose.onNodeWithTag("channel-room").assertIsDisplayed()
        compose.onNodeWithTag("section-Public").performClick()
        compose.onNodeWithTag("channel-room").assertDoesNotExist()
        compose.onNodeWithTag("section-Public").performClick()
        compose.onNodeWithTag("channel-room").assertIsDisplayed()

        compose.onNodeWithTag("filter").performTextInput("ирина")
        compose.onNodeWithTag("channel-room").assertDoesNotExist()
        compose.onNodeWithText("Ирина Тестова").assertIsDisplayed()
        compose.onNodeWithTag("clear-filter", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("channel-room").assertIsDisplayed()
    }

    @Test fun openCachedChatOfflineRefreshAndGoBackWhileWaiting() {
        var state by mutableStateOf(ChatState(directory = directory, directorySync = offline))
        compose.setContent {
            ChatScreen(
                state,
                onOpen = {
                    state = state.copy(selected = it, timeline = Timeline(listOf(latest), savedAt), timelineSync = offline)
                },
                onBack = { state = state.copy(selected = null) },
                onRefresh = { state = state.copy(timelineSync = SyncState(refreshing = true)) },
                onOlder = {}, onSignOut = {},
            )
        }
        compose.onNodeWithTag("channel-dm").performClick()
        compose.onNodeWithTag("channels").assertDoesNotExist()
        compose.onNodeWithTag("sync-status").assertTextContains("Нет сети", substring = true)
        compose.onNodeWithText(latest.text).assertIsDisplayed()
        compose.onNodeWithTag("refresh").performClick()
        compose.onNodeWithTag("sync-status").assertTextContains("Обновляем", substring = true)
        compose.onNodeWithText(latest.text).assertIsDisplayed()
        compose.onNodeWithTag("chat-back").performClick()
        compose.onNodeWithTag("channels").assertIsDisplayed()
        compose.onNodeWithTag("channel-dm").assertIsDisplayed()
    }

    @Test fun retryOlderPageAndStopAtHistoryEnd() {
        var state by mutableStateOf(
            ChatState(
                directory = directory, selected = direct, timeline = Timeline(listOf(latest), savedAt, latest.id),
                olderFailed = true,
            )
        )
        var requests = 0
        compose.setContent {
            ChatScreen(state, {}, {}, {}, onOlder = {
                requests++
                val earlier = latest.copy(id = "first", text = "Первое сообщение", createdAt = savedAt - 1000)
                state = state.copy(timeline = Timeline(listOf(latest, earlier), savedAt), olderFailed = false)
            }, onSignOut = {})
        }
        compose.onNodeWithTag("older").performClick()
        compose.onNodeWithText("Первое сообщение").assertIsDisplayed()
        compose.onNodeWithText(latest.text).assertIsDisplayed()
        compose.onNodeWithTag("older").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun readingOlderMessagesRequestsOnlyVisibleHistory() {
        val posts = List(120) { latest.copy(id = "item-$it", createdAt = savedAt - 1000L * it) }
        val state = ChatState(directory = directory, selected = direct, timeline = Timeline(posts, savedAt))
        var visible = IntRange.EMPTY
        compose.setContent {
            ChatScreen(state, {}, {}, {}, {}, {}, onVisibleHistory = { visible = it })
        }
        compose.runOnIdle { assertEquals(IntRange.EMPTY, visible) }
        compose.onNodeWithTag("timeline").performScrollToIndex(60)
        compose.runOnIdle { assertEquals(1, visible.first) }
        compose.onNodeWithTag("latest").performClick()
        compose.runOnIdle { assertEquals(IntRange.EMPTY, visible) }
    }

    @Test fun lateUnreadPositionSurvivesCachedHeadAndOnlyReadingTheEndAcknowledges() {
        val posts = List(50) { latest.copy(id = "item-$it", text = "Строка $it", createdAt = savedAt - 1000L * it) }
        var state by mutableStateOf(ChatState(directory = directory, selected = direct,
            timeline = Timeline(posts.drop(15), savedAt), timelineSync = SyncState(refreshing = true)))
        val reads = mutableListOf<String>()
        compose.setContent {
            ChatScreen(state, {}, {}, {}, {}, {}, onRead = { channel, head, manual -> reads += "$channel/$head/$manual" })
        }
        compose.onNodeWithTag("post-item-15").assertIsDisplayed()
        compose.runOnIdle {
            state = state.copy(timeline = Timeline(posts, savedAt + 100), unreadStart = ChatBadge(32, 0, posts[32].createdAt),
                timelineSync = SyncState())
        }
        compose.onNodeWithTag("new-messages").assertIsDisplayed()
        compose.onNodeWithTag("post-item-31").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(emptyList<String>(), reads) }
        compose.onNodeWithTag("latest").performClick()
        compose.onNodeWithTag("post-item-0").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(3000) { reads.isNotEmpty() }
        compose.runOnIdle { assertEquals(listOf("dm/item-0/false"), reads) }
    }

    @Test fun manualScrollToNewestIsDistinctFromJumpAndOldPostContext() {
        val posts = List(64) { latest.copy(id = "row-$it", text = "Новость $it", createdAt = savedAt - 1000L * it) }
        var state by mutableStateOf(ChatState(directory = directory, selected = direct,
            timeline = Timeline(posts, savedAt), unreadStart = ChatBadge(48, 48, posts[48].createdAt)))
        val reads = mutableListOf<Boolean>()
        compose.setContent {
            ChatScreen(state, {}, {}, {}, {}, {}, onRead = { _, _, manual -> reads += manual })
        }
        val list = compose.onNodeWithTag("timeline")
        compose.onNodeWithTag("new-messages").assertIsDisplayed()
        list.performScrollToIndex(4)
        list.performTouchInput { swipeUp() }
        compose.onNodeWithTag("post-row-0").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(3000) { reads.isNotEmpty() }
        compose.runOnIdle {
            assertEquals(listOf(true), reads)
            state = state.copy(focusPost = "row-4", contextView = true, unreadStart = null)
        }
        list.performTouchInput { swipeUp() }
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(listOf(true), reads) }
    }

    @Test fun slowRefreshOpensAtSavedProgressAndCountsOnlyCompleteRows() {
        // Keep a real gap between the two viewports even on a tall phone with a compact header.
        val posts = List(150) { latest.copy(id = "item-$it", text = "Строка $it", createdAt = savedAt - 1000L * it) }
        val page = Timeline(posts, savedAt)
        val marker = ChatBadge(145, 0, posts[145].createdAt)
        val stored = ReadPosition("dm", posts[134].id, posts[134].createdAt, marker.lastViewedAt, 11)
        val state = ChatState(directory = directory, selected = direct, timeline = page,
            timelineSync = SyncState(refreshing = true), unreadStart = marker, openingPosition = stored)
        var cursor = stored
        compose.setContent {
            ChatScreen(state, {}, {}, {}, {}, {}, onProgress = { visible ->
                page.advance(marker, cursor, visible)?.let { cursor = it }
            })
        }
        compose.onNodeWithTag("new-messages").assertIsDisplayed()
        compose.onNodeWithTag("post-item-133").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.waitUntil(3000) { cursor != stored }
        val before = compose.runOnIdle { cursor }
        assertTrue(before.seen in 12L..40L)
        val next = posts[page.firstUnread(marker, before)].id
        compose.onNodeWithTag("latest").performClick()
        compose.onNodeWithTag("post-item-0").assertIsDisplayed()
        compose.onNodeWithTag("post-$next").assertIsNotDisplayed()
        compose.mainClock.advanceTimeBy(500)
        compose.runOnIdle { assertEquals(before, cursor) }
    }

    @Test fun serverFolderShowsAggregatedBadgesAndOpensThreadLocally() {
        val room = channel.copy(teamId = "team")
        val folder = SidebarFolder("team:work", "team", "custom", "Команда", "manual", true, listOf(room.id))
        var sidebar by mutableStateOf(SidebarState(listOf(folder), mapOf(room.id to ChatBadge(12, 3, muted = true))))
        val root = latest.copy(channelId = room.id, replyCount = 2)
        var chat by mutableStateOf(ChatState(directory = directory.copy(channels = listOf(room)), connected = true))
        var thread = ""
        val prefs = ThemePreferences().apply { setUnreadCounts(true) }
        compose.setContent {
            CompositionLocalProvider(LocalThemePreferences provides prefs) {
                ChatScreen(chat, {
                    chat = chat.copy(selected = it, timeline = Timeline(listOf(root), savedAt))
                }, {}, {}, {}, {}, sidebar = sidebar,
                    onToggleFolder = { sidebar = sidebar.copy(folds = mapOf(it to false)) },
                    onThread = { thread = it },
                )
            }
        }
        compose.onNodeWithText("12").assertDoesNotExist()
        compose.onNodeWithText("@3").assertDoesNotExist()
        compose.onNodeWithTag("channel-room").assertDoesNotExist()
        compose.onNodeWithTag("section-team:work").performClick()
        compose.onNodeWithTag("channel-room").assertTextContains("12").assertTextContains("@3")
        compose.onNodeWithTag("channel-room").performClick()
        compose.onNodeWithTag("replies-recent").performClick()
        compose.runOnIdle { assertEquals("recent", thread) }
    }
}
